#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

extern void vosk_set_log_level(int);
extern void *vosk_model_new(const char *);
extern void vosk_model_free(void *);
extern void *vosk_recognizer_new_grm(void *, float, const char *);
extern void vosk_recognizer_set_words(void *, int);
extern int vosk_recognizer_accept_waveform_s(void *, const short *, int);
extern const char *vosk_recognizer_result(void *);
extern void vosk_recognizer_reset(void *);
extern void vosk_recognizer_free(void *);

JNIEXPORT jlong JNICALL Java_local_portal_listener_Listener_open(JNIEnv *e, jclass c, jstring path) {
    vosk_set_log_level(-1);
    const char *p = (*e)->GetStringUTFChars(e, path, NULL);
    if (!p) return 0;
    void *model = vosk_model_new(p);
    (*e)->ReleaseStringUTFChars(e, path, p);
    if (!model) return 0;
    void *r = vosk_recognizer_new_grm(model, 16000, "[\"alexa\",\"hey alexa\",\"[unk]\"]");
    vosk_model_free(model);
    if (r) vosk_recognizer_set_words(r, 1);
    return (jlong)(intptr_t)r;
}

JNIEXPORT jstring JNICALL Java_local_portal_listener_Listener_feed(JNIEnv *e, jclass c, jlong h, jshortArray audio, jint n) {
    void *r = (void *)(intptr_t)h;
    if (n <= 0 || n > (*e)->GetArrayLength(e, audio)) return NULL;
    jshort *samples = (*e)->GetShortArrayElements(e, audio, NULL);
    if (!samples) return NULL;
    int result = vosk_recognizer_accept_waveform_s(r, samples, n);
    (*e)->ReleaseShortArrayElements(e, audio, samples, JNI_ABORT);
    if (result < 0) vosk_recognizer_reset(r);
    return result == 1 ? (*e)->NewStringUTF(e, vosk_recognizer_result(r)) : NULL;
}

JNIEXPORT void JNICALL Java_local_portal_listener_Listener_reset(JNIEnv *e, jclass c, jlong h) {
    vosk_recognizer_reset((void *)(intptr_t)h);
}
JNIEXPORT void JNICALL Java_local_portal_listener_Listener_close(JNIEnv *e, jclass c, jlong h) {
    vosk_recognizer_free((void *)(intptr_t)h);
}
