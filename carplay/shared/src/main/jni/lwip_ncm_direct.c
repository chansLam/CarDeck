#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <pthread.h>
#include <stdatomic.h>
#include <fcntl.h>
#include <errno.h>
#include <time.h>
#include <poll.h>
#include <sys/types.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <sys/resource.h>
#include <android/log.h>

#include "lwip/init.h"
#include "lwip/netif.h"
#include "lwip/pbuf.h"
#include "lwip/tcp.h"
#include "lwip/priv/tcp_priv.h"
#include "lwip/udp.h"
#include "lwip/ethip6.h"
#include "lwip/timeouts.h"
#include "netif/ethernet.h"

#define TAG "xcertplay-lwip-direct"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define MAX_RELAY_CONNS 32
#define MAX_UDP_RELAYS 32
#define MAX_DIRECT_PORTS 8
#define MAX_PORT_MAPPINGS 32

#define BUFFER_SIZE 131072
/* Power-of-two SPSC ring size (512 KB) to absorb 1920x720 IDR bursts without stalling lwIP. */
#define DIRECT_RING_CAP (512 * 1024)
#define DIRECT_RING_MASK (DIRECT_RING_CAP - 1)
#define DIRECT_TX_RING_CAP (64 * 1024)
#define DIRECT_TX_RING_MASK (DIRECT_TX_RING_CAP - 1)

#define UDP_UPLINK_MAX 16384
#define NCM_TX_CAP 32
#define NCM_TX_INLINE 2048

#define DESTROY_JOIN_TIMEOUT_MS 1500
#define NCM_THREAD_NICE_FLOOR (-4)
#define MAX_LIVE_CONTEXTS 16

static void set_direct_thread_priority(void) {
    /* Wired NCM/lwIP threads must never exceed nice -4 (audio=-16/-19, video=-16). */
    int target = NCM_THREAD_NICE_FLOOR;
    if (target < -4) target = -4;
    (void)setpriority(PRIO_PROCESS, 0, target);
}

static pthread_once_t direct_lwip_once = PTHREAD_ONCE_INIT;
static pthread_mutex_t direct_lwip_core_lock = PTHREAD_MUTEX_INITIALIZER;
static void init_direct_lwip_once(void) { lwip_init(); }

static pthread_mutex_t direct_live_lock = PTHREAD_MUTEX_INITIALIZER;
static void *direct_live_contexts[MAX_LIVE_CONTEXTS];

typedef struct {
    int active;
    struct tcp_pcb *lwip_pcb;
    int loopback_fd;
    int loopback_connecting;
    uint8_t loopback_to_lwip_buf[BUFFER_SIZE];
    int loopback_to_lwip_head;
    int loopback_to_lwip_len;
    uint8_t lwip_to_loopback_buf[BUFFER_SIZE];
    int lwip_to_loopback_head;
    int lwip_to_loopback_len;
} DirectTcpRelayConn;

typedef struct {
    int active;
    int port;
    struct udp_pcb *lwip_pcb;
    int loopback_fd;
    int uplink;
    ip_addr_t peer_ip;
    u16_t peer_port;
    int has_peer;
    uint32_t tx_packet_count;
} DirectUdpRelay;

typedef struct {
    int active;
    int port;
    int is_tcp;
    int uplink;
    int direct_stream;
    int uplink_bind_logged;
} DirectPortMapping;

typedef struct {
    uint8_t *data;
    int len;
    uint8_t inline_buf[NCM_TX_INLINE];
} DirectTxFrame;

/* Direct in-memory TCP stream (bypasses 127.0.0.1 loopback kernel socket).
 * Producer (lwIP recv callback under core lock) appends into rx_buf;
 * Consumer (Java ScreenStream/AirPlay InputStream reader) drains rx_buf via JNI. */
typedef struct {
    int in_use;
    int port;
    struct tcp_pcb *lwip_pcb;
    uint8_t *rx_buf;          /* DIRECT_RING_CAP bytes, heap-allocated on port registration */
    atomic_uint rx_write_pos; /* monotonically increasing modulo 2^32 */
    atomic_uint rx_read_pos;
    atomic_uint pending_recved;
    atomic_uint stream_gen;
    atomic_int connected;
    atomic_int peer_eof;
    atomic_int closed;
    atomic_int backpressure_active;
    pthread_mutex_t rx_mu;
    pthread_cond_t rx_cv;
    int readers;              /* nativeReadDirect calls touching rx_buf; guarded by rx_mu */

    uint32_t stats_rx_bytes;
    uint32_t stats_backpressure_events;
    uint32_t stats_overflow_drops;
} DirectTcpStream;

typedef struct {
    JavaVM *jvm;
    jobject bridge_obj_global;
    jmethodID on_tx_frame_mid;

    struct netif ncm_netif;
    uint8_t host_mac[6];
    ip6_addr_t host_ip6;

    struct tcp_pcb *listen_pcbs[MAX_PORT_MAPPINGS];
    int num_listen_pcbs;

    DirectPortMapping port_mappings[MAX_PORT_MAPPINGS];
    int num_port_mappings;

    DirectTcpRelayConn tcp_conns[MAX_RELAY_CONNS];
    DirectUdpRelay udp_relays[MAX_UDP_RELAYS];
    DirectTcpStream direct_streams[MAX_DIRECT_PORTS];

    ip_addr_t peer_ip;
    int has_peer_ip;

    pthread_t thread;
    int worker_started;
    atomic_int worker_exited;
    atomic_int running;
    atomic_int started;
    atomic_int wake_pending;
    atomic_int wake_pipe_closed;
    pthread_mutex_t wake_mu;
    int wake_pipe[2];

    DirectTxFrame tx_q[NCM_TX_CAP];
    int tx_head;
    int tx_count;
    pthread_mutex_t tx_mu;
    pthread_cond_t tx_cv;
    pthread_t tx_thread;
    int tx_started;
    atomic_int tx_exited;

    pthread_mutex_t exit_mu;
    pthread_cond_t exit_cv;

    /* Guarded by direct_live_lock: prevents nativeDestroy from freeing ctx while JNI calls run. */
    int active_calls;
    int destroying;
    pthread_cond_t destroy_cv;

    uint32_t stats_rx_frames;
    uint32_t stats_rx_bytes;
    uint32_t stats_rx_drops;
    uint32_t stats_tx_frames;
    uint32_t stats_tx_bytes;
    uint32_t stats_direct_accepted;
    uint32_t stats_direct_closed;
    uint32_t stats_direct_backpressure;
    uint32_t stats_direct_overflow;
    uint32_t stats_loopback_accepted;
} DirectLwipContext;

static int register_direct_ctx(DirectLwipContext *ctx) {
    int registered = 0;
    pthread_mutex_lock(&direct_live_lock);
    for (int i = 0; i < MAX_LIVE_CONTEXTS; i++) {
        if (direct_live_contexts[i] == NULL) {
            direct_live_contexts[i] = ctx;
            registered = 1;
            break;
        }
    }
    pthread_mutex_unlock(&direct_live_lock);
    return registered;
}

static DirectLwipContext *acquire_direct_ctx(jlong handle) {
    DirectLwipContext *candidate = (DirectLwipContext *)(intptr_t)handle;
    if (candidate == NULL) return NULL;
    DirectLwipContext *found = NULL;
    pthread_mutex_lock(&direct_live_lock);
    for (int i = 0; i < MAX_LIVE_CONTEXTS; i++) {
        if (direct_live_contexts[i] == candidate) {
            if (!candidate->destroying) {
                candidate->active_calls++;
                found = candidate;
            }
            break;
        }
    }
    pthread_mutex_unlock(&direct_live_lock);
    return found;
}

static void release_direct_ctx(DirectLwipContext *ctx) {
    if (ctx == NULL) return;
    pthread_mutex_lock(&direct_live_lock);
    ctx->active_calls--;
    if (ctx->destroying && ctx->active_calls == 0) {
        pthread_cond_broadcast(&ctx->destroy_cv);
    }
    pthread_mutex_unlock(&direct_live_lock);
}

static DirectLwipContext *begin_destroy_direct_ctx(jlong handle) {
    DirectLwipContext *candidate = (DirectLwipContext *)(intptr_t)handle;
    if (candidate == NULL) return NULL;
    DirectLwipContext *found = NULL;
    pthread_mutex_lock(&direct_live_lock);
    for (int i = 0; i < MAX_LIVE_CONTEXTS; i++) {
        if (direct_live_contexts[i] == candidate) {
            if (!candidate->destroying) {
                candidate->destroying = 1;
                direct_live_contexts[i] = NULL;
                found = candidate;
            }
            break;
        }
    }
    pthread_mutex_unlock(&direct_live_lock);
    return found;
}

static void release_direct_tx_frame(DirectTxFrame *frame) {
    if (frame->data != NULL && frame->data != frame->inline_buf) free(frame->data);
    frame->data = NULL;
    frame->len = 0;
}

static void mark_direct_exited(DirectLwipContext *ctx, atomic_int *flag) {
    pthread_mutex_lock(&ctx->exit_mu);
    atomic_store(flag, 1);
    pthread_cond_broadcast(&ctx->exit_cv);
    pthread_mutex_unlock(&ctx->exit_mu);
}

static int await_direct_exit(DirectLwipContext *ctx, atomic_int *flag, int timeout_ms) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += timeout_ms / 1000;
    ts.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) {
        ts.tv_sec += 1;
        ts.tv_nsec -= 1000000000L;
    }
    pthread_mutex_lock(&ctx->exit_mu);
    while (!atomic_load(flag)) {
        int rc = pthread_cond_timedwait(&ctx->exit_cv, &ctx->exit_mu, &ts);
        if (rc == ETIMEDOUT) break;
    }
    int done = atomic_load(flag);
    pthread_mutex_unlock(&ctx->exit_mu);
    return done;
}

static void direct_trigger_wake(DirectLwipContext *ctx) {
    if (ctx == NULL || atomic_load(&ctx->wake_pipe_closed)) return;
    if (atomic_exchange(&ctx->wake_pending, 1) != 0) return;
    pthread_mutex_lock(&ctx->wake_mu);
    int fd = ctx->wake_pipe[1];
    if (!atomic_load(&ctx->wake_pipe_closed) && fd >= 0) {
        char ch = 'w';
        (void)write(fd, &ch, 1);
    }
    pthread_mutex_unlock(&ctx->wake_mu);
}

static void direct_close_wake_pipe(DirectLwipContext *ctx) {
    pthread_mutex_lock(&ctx->wake_mu);
    atomic_store(&ctx->wake_pipe_closed, 1);
    if (ctx->wake_pipe[1] >= 0) {
        close(ctx->wake_pipe[1]);
        ctx->wake_pipe[1] = -1;
    }
    if (ctx->wake_pipe[0] >= 0) {
        close(ctx->wake_pipe[0]);
        ctx->wake_pipe[0] = -1;
    }
    pthread_mutex_unlock(&ctx->wake_mu);
}

static err_t direct_netif_output_ip6(struct netif *netif, struct pbuf *p, const ip6_addr_t *ip6addr) {
    return ethip6_output(netif, p, ip6addr);
}

static int direct_jni_offer_frame(DirectLwipContext *ctx, JNIEnv *env, const uint8_t *data, int len) {
    jbyteArray jframe = (*env)->NewByteArray(env, len);
    if (jframe == NULL) return 0;
    (*env)->SetByteArrayRegion(env, jframe, 0, len, (const jbyte *)data);
    jboolean accepted = (*env)->CallBooleanMethod(
        env, ctx->bridge_obj_global, ctx->on_tx_frame_mid, jframe);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        accepted = JNI_FALSE;
    }
    (*env)->DeleteLocalRef(env, jframe);
    return accepted == JNI_TRUE;
}

static void direct_pop_tx_frames(DirectLwipContext *ctx, int count) {
    for (int i = 0; i < count && ctx->tx_count > 0; i++) {
        release_direct_tx_frame(&ctx->tx_q[ctx->tx_head]);
        ctx->tx_head = (ctx->tx_head + 1) % NCM_TX_CAP;
        ctx->tx_count--;
    }
}

static void *direct_ncm_tx_thread(void *arg) {
    DirectLwipContext *ctx = (DirectLwipContext *)arg;
    set_direct_thread_priority();
    JNIEnv *env = NULL;
    if ((*ctx->jvm)->AttachCurrentThread(ctx->jvm, &env, NULL) != 0) {
        mark_direct_exited(ctx, &ctx->tx_exited);
        return NULL;
    }
    while (1) {
        pthread_mutex_lock(&ctx->tx_mu);
        while (ctx->tx_count == 0 && atomic_load(&ctx->running)) {
            pthread_cond_wait(&ctx->tx_cv, &ctx->tx_mu);
        }
        if (!atomic_load(&ctx->running) || ctx->tx_count == 0) {
            pthread_mutex_unlock(&ctx->tx_mu);
            break;
        }
        DirectTxFrame frame = ctx->tx_q[ctx->tx_head];
        pthread_mutex_unlock(&ctx->tx_mu);

        int accepted = direct_jni_offer_frame(ctx, env, frame.data, frame.len);

        pthread_mutex_lock(&ctx->tx_mu);
        if (accepted || !atomic_load(&ctx->running)) direct_pop_tx_frames(ctx, 1);
        pthread_mutex_unlock(&ctx->tx_mu);
        if (!accepted && atomic_load(&ctx->running)) usleep(1500);
    }
    (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
    mark_direct_exited(ctx, &ctx->tx_exited);
    return NULL;
}

static err_t direct_ncm_linkoutput(struct netif *netif, struct pbuf *p) {
    DirectLwipContext *ctx = (DirectLwipContext *)netif->state;
    if (ctx == NULL || !atomic_load(&ctx->running)) return ERR_OK;

    int total_len = p->tot_len;
    if (total_len <= 0 || total_len > 65535) return ERR_VAL;
    uint8_t *heap = NULL;
    if (total_len > NCM_TX_INLINE) {
        heap = (uint8_t *)malloc((size_t)total_len);
        if (heap == NULL) return ERR_MEM;
        pbuf_copy_partial(p, heap, (u16_t)total_len, 0);
    }

    pthread_mutex_lock(&ctx->tx_mu);
    if (!atomic_load(&ctx->running) || ctx->tx_count >= NCM_TX_CAP) {
        pthread_mutex_unlock(&ctx->tx_mu);
        free(heap);
        return ERR_MEM;
    }
    int index = (ctx->tx_head + ctx->tx_count) % NCM_TX_CAP;
    DirectTxFrame *slot = &ctx->tx_q[index];
    if (heap != NULL) {
        slot->data = heap;
    } else {
        pbuf_copy_partial(p, slot->inline_buf, (u16_t)total_len, 0);
        slot->data = slot->inline_buf;
    }
    slot->len = total_len;
    ctx->tx_count++;
    pthread_cond_signal(&ctx->tx_cv);
    pthread_mutex_unlock(&ctx->tx_mu);

    ctx->stats_tx_frames++;
    ctx->stats_tx_bytes += (uint32_t)total_len;
    return ERR_OK;
}

static err_t direct_ncm_netif_init(struct netif *netif) {
    DirectLwipContext *ctx = (DirectLwipContext *)netif->state;
    netif->name[0] = 'd';
    netif->name[1] = 'n';
    netif->output_ip6 = direct_netif_output_ip6;
    netif->linkoutput = direct_ncm_linkoutput;
    netif->mtu = 1500;
    netif->flags = NETIF_FLAG_BROADCAST | NETIF_FLAG_ETHARP | NETIF_FLAG_ETHERNET |
                   NETIF_FLAG_UP | NETIF_FLAG_LINK_UP;
    netif->hwaddr_len = 6;
    memcpy(netif->hwaddr, ctx->host_mac, 6);
    return ERR_OK;
}

static int direct_ring_span(int head, int len) {
    int until_end = BUFFER_SIZE - head;
    return len < until_end ? len : until_end;
}

static void direct_ring_consume(int *head, int *len, int count) {
    *head += count;
    if (*head >= BUFFER_SIZE) *head -= BUFFER_SIZE;
    *len -= count;
    if (*len == 0) *head = 0;
}

/* ---------- Direct SPSC stream helpers ---------- */

static DirectTcpStream *find_direct_stream_by_port(DirectLwipContext *ctx, int port) {
    for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
        if (ctx->direct_streams[i].in_use && ctx->direct_streams[i].port == port) {
            return &ctx->direct_streams[i];
        }
    }
    return NULL;
}

static uint32_t spsc_used(DirectTcpStream *s) {
    uint32_t w = atomic_load_explicit(&s->rx_write_pos, memory_order_acquire);
    uint32_t r = atomic_load_explicit(&s->rx_read_pos, memory_order_acquire);
    return w - r;
}

static uint32_t spsc_free(DirectTcpStream *s) {
    uint32_t used = spsc_used(s);
    return used >= DIRECT_RING_CAP ? 0u : (uint32_t)DIRECT_RING_CAP - used;
}

static void direct_stream_signal_rx(DirectTcpStream *s) {
    pthread_mutex_lock(&s->rx_mu);
    pthread_cond_broadcast(&s->rx_cv);
    pthread_mutex_unlock(&s->rx_mu);
}

static void detach_direct_stream_pcb_locked(DirectLwipContext *ctx, DirectTcpStream *s, int abort_pcb) {
    if (s->lwip_pcb != NULL) {
        struct tcp_pcb *pcb = s->lwip_pcb;
        s->lwip_pcb = NULL;
        tcp_arg(pcb, NULL);
        tcp_recv(pcb, NULL);
        tcp_err(pcb, NULL);
        tcp_poll(pcb, NULL, 0);
        if (abort_pcb) {
            tcp_abort(pcb);
        }
        ctx->stats_direct_closed++;
    }
}

static void flush_direct_stream_recved_locked(DirectLwipContext *ctx) {
    for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
        DirectTcpStream *s = &ctx->direct_streams[i];
        if (!s->in_use) continue;
        if (atomic_load(&s->closed)) {
            if (s->lwip_pcb != NULL) {
                detach_direct_stream_pcb_locked(ctx, s, 1);
            }
            continue;
        }
        if (s->lwip_pcb == NULL) continue;
        uint32_t ack = atomic_exchange(&s->pending_recved, 0);
        while (ack > 0) {
            u16_t chunk = ack > 65535u ? 65535u : (u16_t)ack;
            tcp_recved(s->lwip_pcb, chunk);
            ack -= chunk;
        }
        /* Redeliver any pbuf previously held in refused_data immediately once ring space opens,
         * instead of waiting up to 250ms for tcp_fasttmr. */
        if (s->lwip_pcb != NULL && s->lwip_pcb->refused_data != NULL && spsc_free(s) > 0) {
            (void)tcp_process_refused_data(s->lwip_pcb);
        }
    }
}

static void direct_tcp_stream_err(void *arg, err_t err) {
    (void)err;
    DirectTcpStream *s = (DirectTcpStream *)arg;
    if (s == NULL) return;
    /* PCB is already freed by lwIP before invoking err callback. */
    s->lwip_pcb = NULL;
    atomic_store(&s->peer_eof, 1);
    direct_stream_signal_rx(s);
}

static err_t direct_tcp_stream_poll(void *arg, struct tcp_pcb *tpcb) {
    DirectTcpStream *s = (DirectTcpStream *)arg;
    if (s == NULL || tpcb == NULL) return ERR_OK;
    if (atomic_load(&s->closed)) {
        s->lwip_pcb = NULL;
        tcp_arg(tpcb, NULL);
        tcp_recv(tpcb, NULL);
        tcp_err(tpcb, NULL);
        tcp_poll(tpcb, NULL, 0);
        tcp_abort(tpcb);
        return ERR_ABRT;
    }
    return ERR_OK;
}

static err_t direct_tcp_stream_recv(void *arg, struct tcp_pcb *tpcb, struct pbuf *p, err_t err) {
    (void)err;
    DirectTcpStream *s = (DirectTcpStream *)arg;
    if (s == NULL || !s->in_use || atomic_load(&s->closed)) {
        if (p != NULL) pbuf_free(p);
        return ERR_OK;
    }
    if (p == NULL) {
        /* Peer sent FIN: signal EOF without dropping buffered unread bytes. */
        atomic_store(&s->peer_eof, 1);
        if (tpcb != NULL) {
            tcp_arg(tpcb, NULL);
            tcp_recv(tpcb, NULL);
            tcp_err(tpcb, NULL);
            tcp_poll(tpcb, NULL, 0);
            tcp_close(tpcb);
        }
        s->lwip_pcb = NULL;
        direct_stream_signal_rx(s);
        return ERR_OK;
    }

    uint32_t len = (uint32_t)p->tot_len;
    if (len == 0) {
        pbuf_free(p);
        return ERR_OK;
    }
    if (len > DIRECT_RING_CAP) {
        /* Impossible for a single TCP segment, guard defensively. */
        s->stats_overflow_drops++;
        pbuf_free(p);
        return ERR_OK;
    }

    /* Strict backpressure: never drop ACKed TCP bytes. When the ring has insufficient space,
     * return ERR_MEM so lwIP keeps the pbuf in pcb->refused_data and redelivers it once
     * the Java consumer drains the ring and triggers tcp_recved/refused_data processing. */
    if (spsc_free(s) < len) {
        s->stats_backpressure_events++;
        atomic_store(&s->backpressure_active, 1);
        return ERR_MEM;
    }
    atomic_store(&s->backpressure_active, 0);

    uint32_t w = atomic_load_explicit(&s->rx_write_pos, memory_order_relaxed);
    uint32_t offset = w & DIRECT_RING_MASK;
    uint32_t first = DIRECT_RING_CAP - offset;
    if (first > len) first = len;
    pbuf_copy_partial(p, s->rx_buf + offset, (u16_t)first, 0);
    if (len > first) {
        pbuf_copy_partial(p, s->rx_buf, (u16_t)(len - first), (u16_t)first);
    }
    atomic_store_explicit(&s->rx_write_pos, w + len, memory_order_release);
    s->stats_rx_bytes += len;

    pbuf_free(p);
    direct_stream_signal_rx(s);
    return ERR_OK;
}

/* ---------- Loopback fallback relay for control/event/other TCP & UDP ports ---------- */

static void close_direct_tcp_relay_conn(DirectLwipContext *ctx, DirectTcpRelayConn *conn) {
    (void)ctx;
    if (!conn->active) return;
    conn->active = 0;
    if (conn->loopback_fd >= 0) {
        close(conn->loopback_fd);
        conn->loopback_fd = -1;
    }
    if (conn->lwip_pcb != NULL) {
        tcp_arg(conn->lwip_pcb, NULL);
        tcp_recv(conn->lwip_pcb, NULL);
        tcp_sent(conn->lwip_pcb, NULL);
        tcp_err(conn->lwip_pcb, NULL);
        tcp_poll(conn->lwip_pcb, NULL, 0);
        tcp_abort(conn->lwip_pcb);
        conn->lwip_pcb = NULL;
    }
    conn->loopback_to_lwip_head = 0;
    conn->loopback_to_lwip_len = 0;
    conn->lwip_to_loopback_head = 0;
    conn->lwip_to_loopback_len = 0;
    conn->loopback_connecting = 0;
}

static void close_direct_udp_relay(DirectUdpRelay *relay) {
    if (!relay->active) return;
    relay->active = 0;
    if (relay->loopback_fd >= 0) {
        close(relay->loopback_fd);
        relay->loopback_fd = -1;
    }
    if (relay->lwip_pcb != NULL) {
        udp_recv(relay->lwip_pcb, NULL, NULL);
        udp_remove(relay->lwip_pcb);
        relay->lwip_pcb = NULL;
    }
    relay->has_peer = 0;
    relay->port = 0;
    relay->tx_packet_count = 0;
}

static void direct_udp_relay_recv(void *arg, struct udp_pcb *upcb, struct pbuf *p,
                                  const ip_addr_t *addr, u16_t port) {
    (void)upcb;
    if (p == NULL) return;
    DirectUdpRelay *relay = (DirectUdpRelay *)arg;
    if (relay == NULL || !relay->active || relay->loopback_fd < 0) {
        pbuf_free(p);
        return;
    }
    if (addr != NULL) {
        ip_addr_copy(relay->peer_ip, *addr);
        relay->peer_port = port;
        relay->has_peer = 1;
    }
    struct sockaddr_in sin;
    memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_port = htons((uint16_t)relay->port);
    sin.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    int tot_len = p->tot_len;
    if (tot_len > 0) {
        if (p->next == NULL) {
            sendto(relay->loopback_fd, p->payload, (size_t)p->len, 0,
                   (struct sockaddr *)&sin, sizeof(sin));
        } else {
            uint8_t stack_buf[2048];
            uint8_t *buf = stack_buf;
            if (tot_len > (int)sizeof(stack_buf)) {
                buf = (uint8_t *)malloc((size_t)tot_len);
            }
            if (buf != NULL) {
                pbuf_copy_partial(p, buf, (u16_t)tot_len, 0);
                sendto(relay->loopback_fd, buf, (size_t)tot_len, 0,
                       (struct sockaddr *)&sin, sizeof(sin));
                if (buf != stack_buf) free(buf);
            }
        }
    }
    pbuf_free(p);
}

static void direct_tcp_relay_err(void *arg, err_t err) {
    (void)err;
    DirectTcpRelayConn *conn = (DirectTcpRelayConn *)arg;
    if (conn != NULL) {
        conn->lwip_pcb = NULL;
        if (conn->loopback_fd >= 0) {
            close(conn->loopback_fd);
            conn->loopback_fd = -1;
        }
        conn->active = 0;
    }
}

static void direct_flush_loopback_to_lwip(DirectTcpRelayConn *conn) {
    if (conn == NULL || !conn->active || conn->lwip_pcb == NULL) return;
    if (conn->loopback_to_lwip_len > 0) {
        u16_t snd_buf = tcp_sndbuf(conn->lwip_pcb);
        if (snd_buf > 0) {
            int span = direct_ring_span(conn->loopback_to_lwip_head, conn->loopback_to_lwip_len);
            int max_chunk = span > 65535 ? 65535 : span;
            u16_t to_send = (u16_t)max_chunk;
            if (to_send > snd_buf) to_send = snd_buf;
            err_t wr_err = tcp_write(
                conn->lwip_pcb,
                conn->loopback_to_lwip_buf + conn->loopback_to_lwip_head,
                to_send,
                TCP_WRITE_FLAG_COPY);
            if (wr_err == ERR_OK) {
                tcp_output(conn->lwip_pcb);
                direct_ring_consume(&conn->loopback_to_lwip_head, &conn->loopback_to_lwip_len, to_send);
            }
        }
    }
}

static err_t direct_tcp_relay_sent(void *arg, struct tcp_pcb *tpcb, u16_t len) {
    (void)tpcb;
    (void)len;
    DirectTcpRelayConn *conn = (DirectTcpRelayConn *)arg;
    if (conn != NULL && conn->active) direct_flush_loopback_to_lwip(conn);
    return ERR_OK;
}

static err_t direct_tcp_relay_recv(void *arg, struct tcp_pcb *tpcb, struct pbuf *p, err_t err) {
    (void)tpcb;
    (void)err;
    DirectTcpRelayConn *conn = (DirectTcpRelayConn *)arg;
    if (conn == NULL || !conn->active) {
        if (p != NULL) pbuf_free(p);
        return ERR_OK;
    }
    if (p == NULL) {
        if (conn->loopback_fd >= 0) shutdown(conn->loopback_fd, SHUT_WR);
        return ERR_OK;
    }
    if (p->tot_len > BUFFER_SIZE - conn->lwip_to_loopback_len) return ERR_MEM;
    int tail = conn->lwip_to_loopback_head + conn->lwip_to_loopback_len;
    if (tail >= BUFFER_SIZE) tail -= BUFFER_SIZE;
    int first = BUFFER_SIZE - tail;
    if (first > p->tot_len) first = p->tot_len;
    pbuf_copy_partial(p, conn->lwip_to_loopback_buf + tail, (u16_t)first, 0);
    if (p->tot_len > (u16_t)first) {
        pbuf_copy_partial(p, conn->lwip_to_loopback_buf, (u16_t)(p->tot_len - first), (u16_t)first);
    }
    conn->lwip_to_loopback_len += p->tot_len;
    pbuf_free(p);
    return ERR_OK;
}

static err_t direct_tcp_accept(void *arg, struct tcp_pcb *newpcb, err_t err) {
    (void)err;
    DirectLwipContext *ctx = (DirectLwipContext *)arg;
    if (ctx == NULL || newpcb == NULL) return ERR_VAL;

    ip_addr_copy(ctx->peer_ip, newpcb->remote_ip);
    ctx->has_peer_ip = 1;

    int port = newpcb->local_port;
    DirectTcpStream *direct = find_direct_stream_by_port(ctx, port);
    if (direct != NULL && !atomic_load(&direct->closed)) {
        if (direct->lwip_pcb != NULL) {
            detach_direct_stream_pcb_locked(ctx, direct, 1);
        }
        direct->lwip_pcb = newpcb;
        pthread_mutex_lock(&direct->rx_mu);
        atomic_fetch_add(&direct->stream_gen, 1);
        atomic_store_explicit(&direct->rx_write_pos, 0, memory_order_release);
        atomic_store_explicit(&direct->rx_read_pos, 0, memory_order_release);
        atomic_store(&direct->pending_recved, 0);
        atomic_store(&direct->peer_eof, 0);
        atomic_store(&direct->connected, 1);
        atomic_store(&direct->backpressure_active, 0);
        pthread_cond_broadcast(&direct->rx_cv);
        pthread_mutex_unlock(&direct->rx_mu);
        ctx->stats_direct_accepted++;

        tcp_arg(newpcb, direct);
        tcp_recv(newpcb, direct_tcp_stream_recv);
        tcp_err(newpcb, direct_tcp_stream_err);
        tcp_poll(newpcb, direct_tcp_stream_poll, 2);
        LOGI("lwIP direct accepted TCP stream port=%d (no loopback)", port);
        return ERR_OK;
    }

    DirectTcpRelayConn *conn = NULL;
    for (int i = 0; i < MAX_RELAY_CONNS; i++) {
        if (!ctx->tcp_conns[i].active) {
            conn = &ctx->tcp_conns[i];
            break;
        }
    }
    if (conn == NULL) return ERR_MEM;

    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return ERR_CLSD;

    struct sockaddr_in sin;
    memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_port = htons((uint16_t)port);
    sin.sin_addr.s_addr = inet_addr("127.0.0.1");

    int flags = fcntl(fd, F_GETFL, 0);
    fcntl(fd, F_SETFL, flags | O_NONBLOCK);
    int nodelay = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &nodelay, sizeof(nodelay));
    int buf_sz = 256 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
    int res = connect(fd, (struct sockaddr *)&sin, sizeof(sin));
    if (res < 0 && errno != EINPROGRESS) {
        close(fd);
        return ERR_CONN;
    }

    conn->active = 1;
    conn->lwip_pcb = newpcb;
    conn->loopback_fd = fd;
    conn->loopback_connecting = (res < 0);
    conn->loopback_to_lwip_head = 0;
    conn->loopback_to_lwip_len = 0;
    conn->lwip_to_loopback_head = 0;
    conn->lwip_to_loopback_len = 0;
    ctx->stats_loopback_accepted++;

    tcp_arg(newpcb, conn);
    tcp_recv(newpcb, direct_tcp_relay_recv);
    tcp_err(newpcb, direct_tcp_relay_err);
    tcp_sent(newpcb, direct_tcp_relay_sent);
    return ERR_OK;
}

static struct pbuf *direct_alloc_transport_pbuf(u16_t length) {
    struct pbuf *pooled = pbuf_alloc(PBUF_TRANSPORT, length, PBUF_POOL);
    if (pooled != NULL) return pooled;
    return pbuf_alloc(PBUF_TRANSPORT, length, PBUF_RAM);
}

static void direct_check_loopback(DirectLwipContext *ctx) {
    for (int i = 0; i < MAX_RELAY_CONNS; i++) {
        DirectTcpRelayConn *conn = &ctx->tcp_conns[i];
        if (!conn->active || conn->loopback_fd < 0 || conn->lwip_pcb == NULL) continue;
        if (conn->loopback_connecting) {
            int connect_error = 0;
            socklen_t error_len = sizeof(connect_error);
            if (getsockopt(conn->loopback_fd, SOL_SOCKET, SO_ERROR, &connect_error, &error_len) != 0 ||
                connect_error != 0) {
                if (connect_error == EINPROGRESS || connect_error == EALREADY) continue;
                close_direct_tcp_relay_conn(ctx, conn);
                continue;
            }
            conn->loopback_connecting = 0;
        }
        while (conn->lwip_to_loopback_len > 0) {
            int span = direct_ring_span(conn->lwip_to_loopback_head, conn->lwip_to_loopback_len);
            ssize_t sent = send(conn->loopback_fd, conn->lwip_to_loopback_buf + conn->lwip_to_loopback_head,
                                (size_t)span, MSG_NOSIGNAL);
            if (sent > 0) {
                direct_ring_consume(&conn->lwip_to_loopback_head, &conn->lwip_to_loopback_len, (int)sent);
                int ack = (int)sent;
                while (ack > 0) {
                    u16_t chunk = ack > 65535 ? 65535 : (u16_t)ack;
                    tcp_recved(conn->lwip_pcb, chunk);
                    ack -= chunk;
                }
            } else if (sent < 0 && errno == EINTR) {
                continue;
            } else if (sent < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                break;
            } else {
                close_direct_tcp_relay_conn(ctx, conn);
                break;
            }
        }
        if (!conn->active) continue;
        direct_flush_loopback_to_lwip(conn);

        int space = BUFFER_SIZE - conn->loopback_to_lwip_len;
        if (space > 0) {
            int tail = conn->loopback_to_lwip_head + conn->loopback_to_lwip_len;
            if (tail >= BUFFER_SIZE) tail -= BUFFER_SIZE;
            int span = direct_ring_span(tail, space);
            ssize_t n = read(conn->loopback_fd, conn->loopback_to_lwip_buf + tail, (size_t)span);
            if (n > 0) {
                conn->loopback_to_lwip_len += (int)n;
                direct_flush_loopback_to_lwip(conn);
            } else if (n == 0) {
                close_direct_tcp_relay_conn(ctx, conn);
            } else if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {
                close_direct_tcp_relay_conn(ctx, conn);
            }
        }
    }
}

static void direct_check_udp_loopback(DirectLwipContext *ctx) {
    for (int i = 0; i < MAX_UDP_RELAYS; i++) {
        DirectUdpRelay *relay = &ctx->udp_relays[i];
        if (!relay->active || !relay->uplink || relay->loopback_fd < 0 || relay->lwip_pcb == NULL) continue;
        if (!ctx->has_peer_ip || relay->port == 0) continue;

        uint8_t buf[UDP_UPLINK_MAX];
        while (1) {
            ssize_t n = recvfrom(relay->loopback_fd, buf, sizeof(buf), MSG_TRUNC, NULL, NULL);
            if (n > (ssize_t)sizeof(buf)) continue;
            if (n > 0) {
                struct pbuf *p = direct_alloc_transport_pbuf((u16_t)n);
                if (p != NULL) {
                    pbuf_take(p, buf, (u16_t)n);
                    (void)udp_sendto(relay->lwip_pcb, p, &ctx->peer_ip, (u16_t)relay->port);
                    relay->tx_packet_count++;
                    pbuf_free(p);
                }
            } else {
                break;
            }
        }
    }
}

static int ensure_tcp_listener_locked(DirectLwipContext *ctx, int port) {
    for (int i = 0; i < ctx->num_listen_pcbs; i++) {
        if (ctx->listen_pcbs[i]->local_port == port) return 1;
    }
    if (ctx->num_listen_pcbs >= MAX_PORT_MAPPINGS) return 0;

    struct tcp_pcb *pcb = tcp_new_ip6();
    if (pcb == NULL) return 0;
    tcp_bind_netif(pcb, &ctx->ncm_netif);
    if (tcp_bind(pcb, IP6_ADDR_ANY, (u16_t)port) != ERR_OK) {
        tcp_close(pcb);
        return 0;
    }
    struct tcp_pcb *listener = tcp_listen_with_backlog(pcb, 4);
    if (listener == NULL) {
        tcp_close(pcb);
        return 0;
    }
    tcp_arg(listener, ctx);
    tcp_accept(listener, direct_tcp_accept);
    ctx->listen_pcbs[ctx->num_listen_pcbs++] = listener;
    return 1;
}

static void unregister_direct_port_locked(DirectLwipContext *ctx, int port) {
    for (int i = 0; i < ctx->num_port_mappings; i++) {
        DirectPortMapping *pm = &ctx->port_mappings[i];
        if (pm->port != port || !pm->is_tcp || !pm->direct_stream) continue;
        *pm = ctx->port_mappings[--ctx->num_port_mappings];
        for (int j = 0; j < ctx->num_listen_pcbs; j++) {
            if (ctx->listen_pcbs[j]->local_port != port) continue;
            tcp_close(ctx->listen_pcbs[j]);
            ctx->listen_pcbs[j] = ctx->listen_pcbs[--ctx->num_listen_pcbs];
            ctx->listen_pcbs[ctx->num_listen_pcbs] = NULL;
            break;
        }
        return;
    }
}

static void direct_register_listeners_locked(DirectLwipContext *ctx) {
    for (int m = 0; m < ctx->num_port_mappings; m++) {
        if (!ctx->port_mappings[m].active) continue;
        int port = ctx->port_mappings[m].port;
        int is_tcp = ctx->port_mappings[m].is_tcp;

        if (is_tcp) {
            ensure_tcp_listener_locked(ctx, port);
        } else {
            int already = 0;
            for (int i = 0; i < MAX_UDP_RELAYS; i++) {
                if (ctx->udp_relays[i].active && ctx->udp_relays[i].port == port) {
                    already = 1;
                    break;
                }
            }
            if (already) continue;
            DirectUdpRelay *relay = NULL;
            for (int i = 0; i < MAX_UDP_RELAYS; i++) {
                if (!ctx->udp_relays[i].active) {
                    relay = &ctx->udp_relays[i];
                    break;
                }
            }
            if (relay == NULL) continue;

            struct udp_pcb *pcb = udp_new_ip6();
            if (pcb == NULL) continue;
            udp_bind_netif(pcb, &ctx->ncm_netif);
            if (udp_bind(pcb, IP6_ADDR_ANY, (u16_t)port) != ERR_OK) {
                udp_remove(pcb);
                continue;
            }
            int fd = socket(AF_INET, SOCK_DGRAM, 0);
            if (fd < 0) {
                udp_remove(pcb);
                continue;
            }
            int flags = fcntl(fd, F_GETFL, 0);
            fcntl(fd, F_SETFL, flags | O_NONBLOCK);
            int buf_sz = 256 * 1024;
            setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf_sz, sizeof(buf_sz));
            setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf_sz, sizeof(buf_sz));

            int uplink = ctx->port_mappings[m].uplink;
            if (uplink) {
                int reuse = 1;
                setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
                struct sockaddr_in sin;
                memset(&sin, 0, sizeof(sin));
                sin.sin_family = AF_INET;
                sin.sin_port = htons((uint16_t)port);
                sin.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
                if (bind(fd, (struct sockaddr *)&sin, sizeof(sin)) != 0) {
                    close(fd);
                    udp_remove(pcb);
                    continue;
                }
            }
            relay->active = 1;
            relay->port = port;
            relay->lwip_pcb = pcb;
            relay->loopback_fd = fd;
            relay->uplink = uplink;
            relay->has_peer = 0;
            relay->peer_port = 0;
            relay->tx_packet_count = 0;
            udp_recv(pcb, direct_udp_relay_recv, relay);
        }
    }
}

static void *direct_lwip_worker_thread(void *arg) {
    DirectLwipContext *ctx = (DirectLwipContext *)arg;
    set_direct_thread_priority();

    while (atomic_load(&ctx->running)) {
        pthread_mutex_lock(&direct_lwip_core_lock);

        sys_check_timeouts();
        direct_register_listeners_locked(ctx);
        flush_direct_stream_recved_locked(ctx);
        direct_check_loopback(ctx);
        direct_check_udp_loopback(ctx);

        struct pollfd pfds[1 + MAX_RELAY_CONNS + MAX_UDP_RELAYS];
        nfds_t nfds = 0;
        int wake_pfd_idx = -1;
        int wake_rfd = ctx->wake_pipe[0];
        if (!atomic_load(&ctx->wake_pipe_closed) && wake_rfd >= 0) {
            wake_pfd_idx = (int)nfds;
            pfds[nfds].fd = wake_rfd;
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            nfds++;
        }

        atomic_store(&ctx->wake_pending, 0);

        for (int i = 0; i < MAX_RELAY_CONNS; i++) {
            if (ctx->tcp_conns[i].active && ctx->tcp_conns[i].loopback_fd >= 0) {
                short events = 0;
                if (!ctx->tcp_conns[i].loopback_connecting &&
                    ctx->tcp_conns[i].loopback_to_lwip_len < BUFFER_SIZE) {
                    events |= POLLIN;
                }
                if (ctx->tcp_conns[i].loopback_connecting ||
                    ctx->tcp_conns[i].lwip_to_loopback_len > 0) {
                    events |= POLLOUT;
                }
                if (events != 0) {
                    pfds[nfds].fd = ctx->tcp_conns[i].loopback_fd;
                    pfds[nfds].events = events;
                    pfds[nfds].revents = 0;
                    nfds++;
                }
            }
        }
        for (int i = 0; i < MAX_UDP_RELAYS; i++) {
            if (ctx->udp_relays[i].active && ctx->udp_relays[i].uplink &&
                ctx->udp_relays[i].loopback_fd >= 0) {
                pfds[nfds].fd = ctx->udp_relays[i].loopback_fd;
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                nfds++;
            }
        }

        u32_t sleep_ms = sys_timeouts_sleeptime();
        int poll_timeout_ms;
        if (sleep_ms == SYS_TIMEOUTS_SLEEPTIME_INFINITE || sleep_ms > 250u) {
            poll_timeout_ms = 250;
        } else if (sleep_ms < 1u) {
            poll_timeout_ms = 1;
        } else {
            poll_timeout_ms = (int)sleep_ms;
        }

        pthread_mutex_unlock(&direct_lwip_core_lock);

        int pr = poll(pfds, nfds, poll_timeout_ms);
        if (pr > 0 && wake_pfd_idx >= 0 && !atomic_load(&ctx->wake_pipe_closed) &&
            (pfds[wake_pfd_idx].revents & POLLIN)) {
            char drain[64];
            while (read(wake_rfd, drain, sizeof(drain)) > 0) { }
        }
    }

    mark_direct_exited(ctx, &ctx->worker_exited);
    return NULL;
}

static struct pbuf *direct_alloc_frame_pbuf(u16_t length) {
    if (length > 0 && length <= 1514) {
        struct pbuf *pooled = pbuf_alloc(PBUF_RAW, length, PBUF_POOL);
        if (pooled != NULL) {
            if (pooled->next == NULL && pooled->len == length) return pooled;
            pbuf_free(pooled);
        }
    }
    return pbuf_alloc(PBUF_RAW, length, PBUF_RAM);
}

static void direct_input_ethernet(DirectLwipContext *ctx, const uint8_t *data, int length) {
    pthread_mutex_lock(&direct_lwip_core_lock);
    struct pbuf *p = direct_alloc_frame_pbuf((u16_t)length);
    if (p == NULL) {
        ctx->stats_rx_drops++;
        pthread_mutex_unlock(&direct_lwip_core_lock);
        return;
    }
    memcpy(p->payload, data, (size_t)length);
    ctx->stats_rx_frames++;
    ctx->stats_rx_bytes += (uint32_t)length;

    if (length >= 54) {
        const uint8_t *raw = (const uint8_t *)p->payload;
        uint16_t ethertype = (((uint16_t)raw[12]) << 8) | raw[13];
        if (ethertype == 0x86dd && !ctx->has_peer_ip) {
            const uint8_t *src_ip = raw + 14 + 8;
            int is_zero = 1;
            for (int i = 0; i < 16; i++) {
                if (src_ip[i] != 0) { is_zero = 0; break; }
            }
            if (!is_zero) {
                memcpy(ip_2_ip6(&ctx->peer_ip)->addr, src_ip, 16);
                IP_SET_TYPE_VAL(ctx->peer_ip, IPADDR_TYPE_V6);
                ctx->has_peer_ip = 1;
            }
        }
    }

    err_t err = ctx->ncm_netif.input(p, &ctx->ncm_netif);
    if (err != ERR_OK) {
        ctx->stats_rx_drops++;
        pbuf_free(p);
    }
    pthread_mutex_unlock(&direct_lwip_core_lock);
    direct_trigger_wake(ctx);
}

/* ========================= JNI Exports (minimal surface) ========================= */

JNIEXPORT jlong JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeCreate(
        JNIEnv *env, jobject thiz, jbyteArray hostMacArr, jstring linkLocalStr) {
    if (hostMacArr == NULL || linkLocalStr == NULL || (*env)->GetArrayLength(env, hostMacArr) < 6) {
        return 0;
    }

    DirectLwipContext *ctx = (DirectLwipContext *)calloc(1, sizeof(DirectLwipContext));
    if (ctx == NULL) return 0;
    ctx->wake_pipe[0] = -1;
    ctx->wake_pipe[1] = -1;
    ctx->active_calls = 0;
    ctx->destroying = 0;
    atomic_init(&ctx->running, 0);
    atomic_init(&ctx->started, 0);
    atomic_init(&ctx->wake_pending, 0);
    atomic_init(&ctx->wake_pipe_closed, 0);
    atomic_init(&ctx->worker_exited, 1);
    atomic_init(&ctx->tx_exited, 1);

    (*env)->GetJavaVM(env, &ctx->jvm);
    ctx->bridge_obj_global = (*env)->NewGlobalRef(env, thiz);
    jclass cls = (*env)->GetObjectClass(env, thiz);
    ctx->on_tx_frame_mid = (*env)->GetMethodID(env, cls, "onTxFrame", "([B)Z");
    if (ctx->on_tx_frame_mid == NULL) {
        (*env)->DeleteGlobalRef(env, ctx->bridge_obj_global);
        free(ctx);
        return 0;
    }

    jbyte *mac_bytes = (*env)->GetByteArrayElements(env, hostMacArr, NULL);
    if (mac_bytes == NULL) {
        (*env)->DeleteGlobalRef(env, ctx->bridge_obj_global);
        free(ctx);
        return 0;
    }
    memcpy(ctx->host_mac, mac_bytes, 6);
    (*env)->ReleaseByteArrayElements(env, hostMacArr, mac_bytes, JNI_ABORT);

    const char *ll_str = (*env)->GetStringUTFChars(env, linkLocalStr, NULL);
    if (ll_str == NULL) {
        (*env)->DeleteGlobalRef(env, ctx->bridge_obj_global);
        free(ctx);
        return 0;
    }
    ip6addr_aton(ll_str, &ctx->host_ip6);
    (*env)->ReleaseStringUTFChars(env, linkLocalStr, ll_str);

    if (pipe(ctx->wake_pipe) != 0) {
        (*env)->DeleteGlobalRef(env, ctx->bridge_obj_global);
        free(ctx);
        return 0;
    }
    for (int end = 0; end < 2; end++) {
        int flags = fcntl(ctx->wake_pipe[end], F_GETFL, 0);
        fcntl(ctx->wake_pipe[end], F_SETFL, flags | O_NONBLOCK);
    }
    pthread_mutex_init(&ctx->wake_mu, NULL);
    pthread_mutex_init(&ctx->tx_mu, NULL);
    pthread_cond_init(&ctx->tx_cv, NULL);
    pthread_mutex_init(&ctx->exit_mu, NULL);
    pthread_cond_init(&ctx->exit_cv, NULL);
    pthread_cond_init(&ctx->destroy_cv, NULL);
    for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
        atomic_init(&ctx->direct_streams[i].stream_gen, 0);
        ctx->direct_streams[i].readers = 0;
        pthread_mutex_init(&ctx->direct_streams[i].rx_mu, NULL);
        pthread_cond_init(&ctx->direct_streams[i].rx_cv, NULL);
    }

    pthread_mutex_lock(&direct_lwip_core_lock);
    pthread_once(&direct_lwip_once, init_direct_lwip_once);

    netif_add_noaddr(&ctx->ncm_netif, ctx, direct_ncm_netif_init, ethernet_input);
    netif_set_link_up(&ctx->ncm_netif);
    netif_set_up(&ctx->ncm_netif);

    s8_t idx = 0;
    netif_add_ip6_address(&ctx->ncm_netif, &ctx->host_ip6, &idx);
    netif_ip6_addr_set_state(&ctx->ncm_netif, idx, IP6_ADDR_VALID);

    ip6_addr_t ip6_alt;
    ip6addr_aton("fe80::1", &ip6_alt);
    if (!ip6_addr_cmp(&ctx->host_ip6, &ip6_alt)) {
        s8_t idx1 = 1;
        netif_add_ip6_address(&ctx->ncm_netif, &ip6_alt, &idx1);
        netif_ip6_addr_set_state(&ctx->ncm_netif, idx1, IP6_ADDR_VALID);
    }
    pthread_mutex_unlock(&direct_lwip_core_lock);

    if (!register_direct_ctx(ctx)) {
        LOGE("DirectLwipContext registry full (max=%d)", MAX_LIVE_CONTEXTS);
        pthread_mutex_lock(&direct_lwip_core_lock);
        netif_remove(&ctx->ncm_netif);
        pthread_mutex_unlock(&direct_lwip_core_lock);
        direct_close_wake_pipe(ctx);
        for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
            pthread_cond_destroy(&ctx->direct_streams[i].rx_cv);
            pthread_mutex_destroy(&ctx->direct_streams[i].rx_mu);
        }
        pthread_cond_destroy(&ctx->destroy_cv);
        pthread_cond_destroy(&ctx->tx_cv);
        pthread_mutex_destroy(&ctx->tx_mu);
        pthread_mutex_destroy(&ctx->wake_mu);
        pthread_cond_destroy(&ctx->exit_cv);
        pthread_mutex_destroy(&ctx->exit_mu);
        (*env)->DeleteGlobalRef(env, ctx->bridge_obj_global);
        free(ctx);
        return 0;
    }
    LOGI("DirectLwipContext created");
    return (jlong)(intptr_t)ctx;
}

JNIEXPORT jboolean JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeStart(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    DirectLwipContext *ctx = acquire_direct_ctx(handle);
    if (ctx == NULL) return JNI_FALSE;
    if (atomic_exchange(&ctx->started, 1) != 0) {
        release_direct_ctx(ctx);
        return JNI_TRUE;
    }

    atomic_store(&ctx->running, 1);
    atomic_store(&ctx->tx_exited, 0);
    atomic_store(&ctx->worker_exited, 0);

    if (pthread_create(&ctx->tx_thread, NULL, direct_ncm_tx_thread, ctx) == 0) {
        ctx->tx_started = 1;
    } else {
        atomic_store(&ctx->tx_exited, 1);
    }
    if (pthread_create(&ctx->thread, NULL, direct_lwip_worker_thread, ctx) == 0) {
        ctx->worker_started = 1;
    } else {
        atomic_store(&ctx->worker_exited, 1);
        atomic_store(&ctx->running, 0);
        if (ctx->tx_started) {
            pthread_mutex_lock(&ctx->tx_mu);
            pthread_cond_broadcast(&ctx->tx_cv);
            pthread_mutex_unlock(&ctx->tx_mu);
            pthread_join(ctx->tx_thread, NULL);
            ctx->tx_started = 0;
        }
        atomic_store(&ctx->started, 0);
        release_direct_ctx(ctx);
        return JNI_FALSE;
    }
    release_direct_ctx(ctx);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeStop(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    DirectLwipContext *ctx = acquire_direct_ctx(handle);
    if (ctx == NULL) return;
    atomic_store(&ctx->running, 0);
    atomic_store(&ctx->wake_pending, 0);
    direct_trigger_wake(ctx);
    pthread_mutex_lock(&ctx->tx_mu);
    pthread_cond_broadcast(&ctx->tx_cv);
    pthread_mutex_unlock(&ctx->tx_mu);
    for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
        DirectTcpStream *s = &ctx->direct_streams[i];
        if (s->in_use) {
            atomic_store(&s->closed, 1);
            direct_stream_signal_rx(s);
        }
    }
    release_direct_ctx(ctx);
}

JNIEXPORT void JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeInputFrame(
        JNIEnv *env, jobject thiz, jlong handle, jbyteArray frameArr, jint length) {
    (void)thiz;
    if (frameArr == NULL || length <= 0 || length > 65535) return;
    DirectLwipContext *ctx = acquire_direct_ctx(handle);
    if (ctx == NULL) return;
    if (!atomic_load(&ctx->running)) {
        release_direct_ctx(ctx);
        return;
    }
    uint8_t stack_buf[NCM_TX_INLINE];
    uint8_t *copy = stack_buf;
    if (length > NCM_TX_INLINE) {
        copy = (uint8_t *)malloc((size_t)length);
        if (copy == NULL) {
            release_direct_ctx(ctx);
            return;
        }
    }
    (*env)->GetByteArrayRegion(env, frameArr, 0, length, (jbyte *)copy);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        if (copy != stack_buf) free(copy);
        release_direct_ctx(ctx);
        return;
    }
    direct_input_ethernet(ctx, copy, length);
    if (copy != stack_buf) free(copy);
    release_direct_ctx(ctx);
}

JNIEXPORT jint JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeRegisterPort(
        JNIEnv *env, jobject thiz, jlong handle, jint port, jboolean isTcp,
        jboolean uplink, jboolean directStream) {
    (void)env;
    (void)thiz;
    if (port <= 0 || port > 65535 || (isTcp && uplink)) return -1;
    DirectLwipContext *ctx = acquire_direct_ctx(handle);
    if (ctx == NULL) return -1;

    pthread_mutex_lock(&direct_lwip_core_lock);
    int result = -1;
    DirectPortMapping *mapping = NULL;
    for (int i = 0; i < ctx->num_port_mappings; i++) {
        DirectPortMapping *pm = &ctx->port_mappings[i];
        if (pm->port == port && pm->is_tcp == !!isTcp && pm->uplink == !!uplink) {
            mapping = pm;
            break;
        }
    }
    if (mapping == NULL && ctx->num_port_mappings >= MAX_PORT_MAPPINGS) goto done;
    if (mapping != NULL && mapping->direct_stream != (isTcp && directStream)) goto done;

    if (isTcp && directStream) {
        int slot = -1;
        for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
            DirectTcpStream *s = &ctx->direct_streams[i];
            if (s->in_use && s->port == port) {
                // Never reuse a ring while a previous close is draining readers.
                if (!atomic_load(&s->closed)) result = i;
                goto done;
            }
            if (!s->in_use && slot < 0) slot = i;
        }
        if (slot < 0) goto done;
        uint8_t *ring = malloc(DIRECT_RING_CAP);
        if (ring == NULL) goto done;
        // Publish a stream ID only after lwIP has actually bound the port.
        if (!ensure_tcp_listener_locked(ctx, port)) {
            free(ring);
            goto done;
        }
        DirectTcpStream *s = &ctx->direct_streams[slot];
        pthread_mutex_lock(&s->rx_mu);
        s->in_use = 1;
        s->port = port;
        s->lwip_pcb = NULL;
        s->rx_buf = ring;
        atomic_store(&s->rx_write_pos, 0);
        atomic_store(&s->rx_read_pos, 0);
        atomic_store(&s->pending_recved, 0);
        atomic_fetch_add(&s->stream_gen, 1);
        atomic_store(&s->connected, 0);
        atomic_store(&s->peer_eof, 0);
        atomic_store(&s->closed, 0);
        atomic_store(&s->backpressure_active, 0);
        s->stats_rx_bytes = 0;
        s->stats_backpressure_events = 0;
        s->stats_overflow_drops = 0;
        pthread_mutex_unlock(&s->rx_mu);
        result = slot;
    } else {
        result = 0;
    }

    if (mapping == NULL) {
        ctx->port_mappings[ctx->num_port_mappings++] = (DirectPortMapping) {
            .port = port, .is_tcp = !!isTcp, .uplink = !!uplink,
            .direct_stream = isTcp && directStream, .active = 1,
        };
    }
done:
    pthread_mutex_unlock(&direct_lwip_core_lock);
    if (result >= 0) direct_trigger_wake(ctx);
    release_direct_ctx(ctx);
    return result;
}

/* Body of nativeReadDirect. The caller holds a ctx reference and a reader slot on [s]
 * (s->readers), so nativeCloseDirectStream cannot free rx_buf underneath this copy.
 * Returns >0 bytes read, 0 on timeout, -1 on EOF/closed. */
static jint direct_read_stream(JNIEnv *env, DirectLwipContext *ctx, DirectTcpStream *s,
                               jbyteArray outBuf, jint offset, jint length, jint timeoutMs) {
    uint32_t gen = atomic_load(&s->stream_gen);
    uint32_t avail = spsc_used(s);
    if (avail == 0) {
        if (atomic_load(&s->closed) || !atomic_load(&ctx->running)) {
            return -1;
        }
        if (atomic_load(&s->peer_eof)) {
            return -1;
        }

        struct timespec ts;
        if (timeoutMs > 0) {
            clock_gettime(CLOCK_REALTIME, &ts);
            ts.tv_sec += timeoutMs / 1000;
            ts.tv_nsec += (long)(timeoutMs % 1000) * 1000000L;
            if (ts.tv_nsec >= 1000000000L) {
                ts.tv_sec += 1;
                ts.tv_nsec -= 1000000000L;
            }
        }
        pthread_mutex_lock(&s->rx_mu);
        while ((avail = spsc_used(s)) == 0 &&
               !atomic_load(&s->closed) &&
               !atomic_load(&s->peer_eof) &&
               atomic_load(&ctx->running)) {
            if (timeoutMs > 0) {
                int rc = pthread_cond_timedwait(&s->rx_cv, &s->rx_mu, &ts);
                if (rc == ETIMEDOUT) break;
            } else {
                pthread_cond_wait(&s->rx_cv, &s->rx_mu);
            }
        }
        gen = atomic_load(&s->stream_gen);
        avail = spsc_used(s);
        pthread_mutex_unlock(&s->rx_mu);
        if (avail == 0) {
            return (atomic_load(&s->closed) || atomic_load(&s->peer_eof) || !atomic_load(&ctx->running))
                ? -1 : 0;
        }
    }

    uint32_t to_read = avail < (uint32_t)length ? avail : (uint32_t)length;
    uint32_t r = atomic_load_explicit(&s->rx_read_pos, memory_order_relaxed);
    uint32_t pos = r & DIRECT_RING_MASK;
    uint32_t first = DIRECT_RING_CAP - pos;
    if (first > to_read) first = to_read;

    (*env)->SetByteArrayRegion(env, outBuf, offset, (jsize)first, (const jbyte *)(s->rx_buf + pos));
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return -1;
    }
    if (to_read > first) {
        (*env)->SetByteArrayRegion(
            env, outBuf, offset + (jint)first, (jsize)(to_read - first), (const jbyte *)s->rx_buf);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            return -1;
        }
    }

    int committed = 0;
    pthread_mutex_lock(&s->rx_mu);
    if (atomic_load(&s->stream_gen) == gen && !atomic_load(&s->closed)) {
        atomic_store_explicit(&s->rx_read_pos, r + to_read, memory_order_release);
        atomic_fetch_add(&s->pending_recved, to_read);
        committed = 1;
    }
    pthread_mutex_unlock(&s->rx_mu);
    if (committed) {
        direct_trigger_wake(ctx);
    }
    return committed ? (jint)to_read : 0;
}

/* Blocks until at least 1 byte is available in the direct SPSC ring, EOF, close, or timeout.
 * Returns >0 bytes read, 0 on timeout, -1 on EOF/closed. */
/* Core lock held. A closed stream with port zero has already detached its listener.
 * The last reader reclaims the slot if a JNI read was still using the ring at close. */
static void reclaim_direct_ring_locked(DirectTcpStream *s) {
    pthread_mutex_lock(&s->rx_mu);
    if (s->in_use && s->port == 0 && s->readers == 0 && atomic_load(&s->closed)) {
        free(s->rx_buf);
        s->rx_buf = NULL;
        s->in_use = 0;
        atomic_fetch_add(&s->stream_gen, 1);
    }
    pthread_mutex_unlock(&s->rx_mu);
}

JNIEXPORT jint JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeReadDirect(
        JNIEnv *env, jobject thiz, jlong handle, jint streamId,
        jbyteArray outBuf, jint offset, jint length, jint timeoutMs) {
    (void)thiz;
    if (streamId < 0 || streamId >= MAX_DIRECT_PORTS ||
        outBuf == NULL || offset < 0 || length <= 0) {
        return -1;
    }
    jsize outLen = (*env)->GetArrayLength(env, outBuf);
    if (length > outLen || offset > outLen - length) {
        return -1;
    }
    DirectLwipContext *ctx = acquire_direct_ctx(handle);
    if (ctx == NULL) return -1;

    DirectTcpStream *s = &ctx->direct_streams[streamId];
    /* Register as a reader under rx_mu. A close sets `closed` first and then waits for
     * readers == 0 before freeing rx_buf, so a reader admitted here keeps the ring alive. */
    pthread_mutex_lock(&s->rx_mu);
    if (!s->in_use || s->rx_buf == NULL || atomic_load(&s->closed)) {
        pthread_mutex_unlock(&s->rx_mu);
        release_direct_ctx(ctx);
        return -1;
    }
    s->readers++;
    pthread_mutex_unlock(&s->rx_mu);

    jint result = direct_read_stream(env, ctx, s, outBuf, offset, length, timeoutMs);

    pthread_mutex_lock(&s->rx_mu);
    s->readers--;
    int reclaim = s->readers == 0 && atomic_load(&s->closed);
    pthread_mutex_unlock(&s->rx_mu);
    if (reclaim) {
        pthread_mutex_lock(&direct_lwip_core_lock);
        reclaim_direct_ring_locked(s);
        pthread_mutex_unlock(&direct_lwip_core_lock);
    }
    release_direct_ctx(ctx);
    return result;
}

JNIEXPORT void JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeCloseDirectStream(
        JNIEnv *env, jobject thiz, jlong handle, jint streamId) {
    (void)env;
    (void)thiz;
    if (streamId < 0 || streamId >= MAX_DIRECT_PORTS) return;
    DirectLwipContext *ctx = acquire_direct_ctx(handle);
    if (ctx == NULL) return;
    DirectTcpStream *s = &ctx->direct_streams[streamId];
    pthread_mutex_lock(&direct_lwip_core_lock);
    if (s->in_use && s->port != 0) {
        atomic_store(&s->closed, 1);
        detach_direct_stream_pcb_locked(ctx, s, 1);
        unregister_direct_port_locked(ctx, s->port);
        s->port = 0;
        direct_stream_signal_rx(s);
        reclaim_direct_ring_locked(s);
    }
    pthread_mutex_unlock(&direct_lwip_core_lock);
    direct_trigger_wake(ctx);
    release_direct_ctx(ctx);
}

JNIEXPORT jstring JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeGetStats(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void)thiz;
    DirectLwipContext *ctx = acquire_direct_ctx(handle);
    if (ctx == NULL) return (*env)->NewStringUTF(env, "direct handle null");

    pthread_mutex_lock(&direct_lwip_core_lock);
    uint32_t direct_rx_bytes = 0;
    uint32_t direct_bp = 0;
    uint32_t direct_ovf = 0;
    int direct_active = 0;
    for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
        DirectTcpStream *s = &ctx->direct_streams[i];
        if (!s->in_use) continue;
        if (!atomic_load(&s->closed)) direct_active++;
        direct_rx_bytes += s->stats_rx_bytes;
        direct_bp += s->stats_backpressure_events;
        direct_ovf += s->stats_overflow_drops;
    }
    char buf[384];
    snprintf(buf, sizeof(buf),
             "direct=on active=%d accepted=%u closed=%u direct_rx_bytes=%u bp=%u ovf=%u "
             "loopback_acc=%u rx_frames=%u rx_bytes=%u rx_drops=%u tx_frames=%u tx_bytes=%u",
             direct_active, ctx->stats_direct_accepted, ctx->stats_direct_closed,
             direct_rx_bytes, direct_bp, direct_ovf,
             ctx->stats_loopback_accepted,
             ctx->stats_rx_frames, ctx->stats_rx_bytes, ctx->stats_rx_drops,
             ctx->stats_tx_frames, ctx->stats_tx_bytes);
    pthread_mutex_unlock(&direct_lwip_core_lock);
    release_direct_ctx(ctx);
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT void JNICALL
Java_com_android_systemui_carplay_xcertplay_network_DirectNcmBridge_nativeDestroy(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void)thiz;
    DirectLwipContext *ctx = begin_destroy_direct_ctx(handle);
    if (ctx == NULL) {
        LOGW("direct nativeDestroy ignored duplicate/unknown handle");
        return;
    }

    atomic_store(&ctx->running, 0);
    atomic_store(&ctx->wake_pending, 0);
    direct_trigger_wake(ctx);
    pthread_mutex_lock(&ctx->tx_mu);
    pthread_cond_broadcast(&ctx->tx_cv);
    pthread_mutex_unlock(&ctx->tx_mu);
    for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
        DirectTcpStream *s = &ctx->direct_streams[i];
        if (s->in_use) {
            atomic_store(&s->closed, 1);
            direct_stream_signal_rx(s);
        }
    }

    int worker_joined = 1;
    if (ctx->worker_started) {
        if (await_direct_exit(ctx, &ctx->worker_exited, DESTROY_JOIN_TIMEOUT_MS)) {
            pthread_join(ctx->thread, NULL);
        } else {
            worker_joined = 0;
            LOGW("direct nativeDestroy timed out waiting for worker; detaching");
            pthread_detach(ctx->thread);
        }
    }
    int tx_joined = 1;
    if (ctx->tx_started) {
        if (await_direct_exit(ctx, &ctx->tx_exited, DESTROY_JOIN_TIMEOUT_MS)) {
            pthread_join(ctx->tx_thread, NULL);
        } else {
            tx_joined = 0;
            LOGW("direct nativeDestroy timed out waiting for tx thread; detaching");
            pthread_detach(ctx->tx_thread);
        }
    }

    /* Wait for all in-flight JNI calls (e.g. nativeReadDirect) to release ctx before freeing memory. */
    pthread_mutex_lock(&direct_live_lock);
    while (ctx->active_calls > 0) {
        pthread_cond_wait(&ctx->destroy_cv, &direct_live_lock);
    }
    pthread_mutex_unlock(&direct_live_lock);

    direct_close_wake_pipe(ctx);

    pthread_mutex_lock(&direct_lwip_core_lock);
    for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
        DirectTcpStream *s = &ctx->direct_streams[i];
        if (s->in_use) {
            detach_direct_stream_pcb_locked(ctx, s, 1);
            s->in_use = 0;
        }
    }
    for (int i = 0; i < MAX_RELAY_CONNS; i++) {
        close_direct_tcp_relay_conn(ctx, &ctx->tcp_conns[i]);
    }
    for (int i = 0; i < MAX_UDP_RELAYS; i++) {
        close_direct_udp_relay(&ctx->udp_relays[i]);
    }
    for (int i = 0; i < ctx->num_listen_pcbs; i++) {
        if (ctx->listen_pcbs[i] != NULL) {
            tcp_close(ctx->listen_pcbs[i]);
            ctx->listen_pcbs[i] = NULL;
        }
    }
    netif_remove(&ctx->ncm_netif);
    pthread_mutex_unlock(&direct_lwip_core_lock);

    if (tx_joined) {
        pthread_mutex_lock(&ctx->tx_mu);
        for (int i = 0; i < NCM_TX_CAP; i++) release_direct_tx_frame(&ctx->tx_q[i]);
        ctx->tx_head = 0;
        ctx->tx_count = 0;
        pthread_mutex_unlock(&ctx->tx_mu);
    }

    if (worker_joined && tx_joined) {
        for (int i = 0; i < MAX_DIRECT_PORTS; i++) {
            DirectTcpStream *s = &ctx->direct_streams[i];
            if (s->rx_buf != NULL) {
                free(s->rx_buf);
                s->rx_buf = NULL;
            }
            pthread_cond_destroy(&s->rx_cv);
            pthread_mutex_destroy(&s->rx_mu);
        }
        pthread_cond_destroy(&ctx->destroy_cv);
        pthread_cond_destroy(&ctx->tx_cv);
        pthread_mutex_destroy(&ctx->tx_mu);
        pthread_mutex_destroy(&ctx->wake_mu);
        pthread_cond_destroy(&ctx->exit_cv);
        pthread_mutex_destroy(&ctx->exit_mu);
        if (ctx->bridge_obj_global != NULL) {
            (*env)->DeleteGlobalRef(env, ctx->bridge_obj_global);
            ctx->bridge_obj_global = NULL;
        }
        free(ctx);
    } else {
        LOGW("direct nativeDestroy retained ctx safely after join timeout (worker=%d tx=%d)",
             worker_joined, tx_joined);
    }
}
