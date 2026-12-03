#ifndef LWIP_LWIPOPTS_DIRECT_H
#define LWIP_LWIPOPTS_DIRECT_H

/* Isolated lwIP configuration for liblwip_ncm_direct.so (wired zero-copy direct path).
 * Built as an independent shared library with -fvisibility=hidden so none of its
 * global pools or symbols leak out of the module. */

#define NO_SYS                          1
#define SYS_LIGHTWEIGHT_PROT            0
#define LWIP_DONT_PROVIDE_BYTEORDER_FUNCTIONS 1
#define MEM_ALIGNMENT                   4
#define MEM_SIZE                        (512 * 1024)

#define MEMP_NUM_PBUF                   128
#define MEMP_NUM_RAW_PCB                4
#define MEMP_NUM_UDP_PCB                32
#define MEMP_NUM_TCP_PCB                32
#define MEMP_NUM_TCP_PCB_LISTEN         16
#define MEMP_NUM_TCP_SEG                384

#define PBUF_POOL_SIZE                  256
#define PBUF_POOL_BUFSIZE               1600

#define LWIP_ARP                        1
#define LWIP_ETHERNET                   1
#define LWIP_RAW                        1

#define LWIP_IPV4                       1
#define LWIP_IPV6                       1
#define LWIP_IPV6_SCOPES                0
#define LWIP_IPV6_SCOPES_DEBUG          0
#define LWIP_IPV6_NUM_ADDRESSES         3
#define LWIP_IPV6_FORWARD               0
#define LWIP_IPV6_FRAG                  0
#define LWIP_IPV6_REASS                 0
#define LWIP_IPV6_AUTOCONFIG            1
#define LWIP_IPV6_DUP_DETECT_ATTEMPTS   0

#define LWIP_ICMP6                      1
#define LWIP_ND6                        1
#define LWIP_ND6_NUM_NEIGHBORS          4
#define LWIP_ND6_NUM_DESTINATIONS       4
#define LWIP_ND6_NUM_PREFIXES           4
#define LWIP_ND6_MAX_MULTICAST_SOLICIT  0

#define LWIP_TCP                        1
#define LWIP_WND_SCALE                  1
#define TCP_RCV_SCALE                   2
#define TCP_MSS                         1440
#define TCP_WND                         (90 * TCP_MSS)
#define TCP_SND_BUF                     (44 * TCP_MSS)
#define TCP_SND_QUEUELEN                160
#define TCP_LISTEN_BACKLOG              1

#define LWIP_UDP                        1
#define UDP_TTL                         255

#define LWIP_DNS                        0
#define LWIP_DHCP                       0
#define LWIP_AUTOIP                     0
#define LWIP_NETCONN                    0
#define LWIP_SOCKET                     0
#define LWIP_STATS                      0

#define CHECKSUM_GEN_IP                 1
#define CHECKSUM_GEN_UDP                1
#define CHECKSUM_GEN_TCP                1
#define CHECKSUM_GEN_ICMP6              1
#define CHECKSUM_CHECK_IP               1
#define CHECKSUM_CHECK_UDP              1
#define CHECKSUM_CHECK_TCP              1
#define CHECKSUM_CHECK_ICMP6            1

#endif /* LWIP_LWIPOPTS_DIRECT_H */
