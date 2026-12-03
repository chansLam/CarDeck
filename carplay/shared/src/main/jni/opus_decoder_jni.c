#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <opus.h>

/*
 * Software Opus decoder, compiled into the same opus_microphone shared library
 * as the microphone encoder. One raw Opus access unit becomes PCM16LE.
 * 48 kHz, 1 or 2 channels, decoded at up to 2880 samples/frame (60 ms).
 * Needed because KitKat (API 19) has no MediaCodec Opus decoder: without this
 * fallback, telephony and navigation downlinks (which iOS insists on sending
 * as OPUS) are dropped and calls/navigation are silent.
 */

enum { MAX_FRAME_SAMPLES = 2880, MAX_CHANNELS = 2, MAX_PACKET_STACK_BYTES = 1500 };

typedef struct {
    OpusDecoder *decoder;
    int channels;
    opus_int16 pcm[MAX_FRAME_SAMPLES * MAX_CHANNELS];
} OpusDecoderState;

static OpusDecoderState *state_from_handle(jlong handle) {
    return (OpusDecoderState *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL
Java_com_android_systemui_carplay_media_NativeOpusDecoder_nativeCreate(
        JNIEnv *env, jclass clazz, jint sampleRate, jint channels) {
    (void)env;
    (void)clazz;
    if (sampleRate <= 0 || channels < 1 || channels > MAX_CHANNELS) return 0;

    OpusDecoderState *state = (OpusDecoderState *)calloc(1, sizeof(OpusDecoderState));
    if (state == NULL) return 0;

    int error = OPUS_OK;
    state->decoder = opus_decoder_create(sampleRate, channels, &error);
    if (state->decoder == NULL || error != OPUS_OK) {
        if (state->decoder != NULL) opus_decoder_destroy(state->decoder);
        free(state);
        return 0;
    }
    state->channels = channels;
    return (jlong)(intptr_t)state;
}

static int decode_packet_to_state(
        JNIEnv *env, OpusDecoderState *state, jbyteArray packet, jint offset, jint length) {
    jsize capacity = (*env)->GetArrayLength(env, packet);
    if (offset < 0 || length <= 0 || offset > capacity || length > capacity - offset) {
        return -1;
    }
    unsigned char stack_pkt[MAX_PACKET_STACK_BYTES];
    unsigned char *in_buf = stack_pkt;
    jbyte *pinned = NULL;
    if (length <= MAX_PACKET_STACK_BYTES) {
        (*env)->GetByteArrayRegion(env, packet, offset, length, (jbyte *)stack_pkt);
        if ((*env)->ExceptionCheck(env)) return -1;
    } else {
        pinned = (*env)->GetByteArrayElements(env, packet, NULL);
        if (pinned == NULL) return -1;
        in_buf = (unsigned char *)(pinned + offset);
    }

    int samples = opus_decode(state->decoder, in_buf, length, state->pcm, MAX_FRAME_SAMPLES, 0);
    if (pinned != NULL) {
        (*env)->ReleaseByteArrayElements(env, packet, pinned, JNI_ABORT);
    }
    if (samples < 0) return -1;
    return samples * state->channels * (int)sizeof(opus_int16);
}

JNIEXPORT jbyteArray JNICALL
Java_com_android_systemui_carplay_media_NativeOpusDecoder_nativeDecode(
        JNIEnv *env, jclass clazz, jlong handle, jbyteArray packet,
        jint offset, jint length) {
    (void)clazz;
    OpusDecoderState *state = state_from_handle(handle);
    if (state == NULL || state->decoder == NULL || packet == NULL) return NULL;

    int bytes = decode_packet_to_state(env, state, packet, offset, length);
    if (bytes < 0) return NULL;

    jbyteArray out = (*env)->NewByteArray(env, bytes);
    if (out == NULL) return NULL;
    if (bytes > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, bytes, (const jbyte *)state->pcm);
    }
    return out;
}

JNIEXPORT jint JNICALL
Java_com_android_systemui_carplay_media_NativeOpusDecoder_nativeDecodeInto(
        JNIEnv *env, jclass clazz, jlong handle, jbyteArray packet,
        jint offset, jint length, jbyteArray output) {
    (void)clazz;
    OpusDecoderState *state = state_from_handle(handle);
    if (state == NULL || state->decoder == NULL || packet == NULL || output == NULL) return -1;

    int bytes = decode_packet_to_state(env, state, packet, offset, length);
    if (bytes < 0) return -1;
    if (bytes > (*env)->GetArrayLength(env, output)) return -1;
    if (bytes > 0) {
        (*env)->SetByteArrayRegion(env, output, 0, bytes, (const jbyte *)state->pcm);
        if ((*env)->ExceptionCheck(env)) return -1;
    }
    return bytes;
}

JNIEXPORT void JNICALL
Java_com_android_systemui_carplay_media_NativeOpusDecoder_nativeDestroy(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    OpusDecoderState *state = state_from_handle(handle);
    if (state == NULL) return;
    if (state->decoder != NULL) opus_decoder_destroy(state->decoder);
    free(state);
}
