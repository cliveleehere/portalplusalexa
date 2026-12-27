#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

extern void vosk_set_log_level(int);
extern void *vosk_model_new(const char *);
extern void vosk_model_free(void *);
extern void *vosk_recognizer_new(void *, float);
extern void *vosk_recognizer_new_grm(void *, float, const char *);
extern void vosk_recognizer_set_words(void *, int);
extern void vosk_recognizer_set_partial_words(void *, int);
extern int vosk_recognizer_accept_waveform_s(void *, const short *, int);
extern const char *vosk_recognizer_result(void *);
extern const char *vosk_recognizer_partial_result(void *);
extern void vosk_recognizer_reset(void *);
extern void vosk_recognizer_free(void *);

JNIEXPORT jlongArray JNICALL Java_local_portal_listener_Listener_open(JNIEnv *e, jclass c, jstring path) {
    vosk_set_log_level(-1);
    const char *p = (*e)->GetStringUTFChars(e, path, NULL);
    if (!p) return 0;
    void *model = vosk_model_new(p);
    (*e)->ReleaseStringUTFChars(e, path, p);
    if (!model) return 0;
    void *r = vosk_recognizer_new_grm(model, 16000, "[\"alexa\",\"hey alexa\",\"[unk]\"]");
    void *speech = vosk_recognizer_new(model, 16000);
    vosk_model_free(model);
    if (r) {
        vosk_recognizer_set_words(r, 1);
        vosk_recognizer_set_partial_words(r, 1);
    }
    jlongArray handles = (*e)->NewLongArray(e, 2);
    if (!handles) {
        if (r) vosk_recognizer_free(r);
        if (speech) vosk_recognizer_free(speech);
        return NULL;
    }
    jlong values[] = { (jlong)(intptr_t)r, (jlong)(intptr_t)speech };
    (*e)->SetLongArrayRegion(e, handles, 0, 2, values);
    return handles;
}

JNIEXPORT jstring JNICALL Java_local_portal_listener_Listener_feed(JNIEnv *e, jclass c, jlong h, jshortArray audio, jint n, jboolean partial) {
    void *r = (void *)(intptr_t)h;
    if (n <= 0 || n > (*e)->GetArrayLength(e, audio)) return NULL;
    jshort *samples = (*e)->GetShortArrayElements(e, audio, NULL);
    if (!samples) return NULL;
    int result = vosk_recognizer_accept_waveform_s(r, samples, n);
    (*e)->ReleaseShortArrayElements(e, audio, samples, JNI_ABORT);
    if (result < 0) {
        vosk_recognizer_reset(r);
        return NULL;
    }
    if (result == 0 && !partial) return NULL;
    const char *json = result == 1 ? vosk_recognizer_result(r) : vosk_recognizer_partial_result(r);
    return (*e)->NewStringUTF(e, json);
}

JNIEXPORT void JNICALL Java_local_portal_listener_Listener_reset(JNIEnv *e, jclass c, jlong h) {
    vosk_recognizer_reset((void *)(intptr_t)h);
}
JNIEXPORT void JNICALL Java_local_portal_listener_Listener_close(JNIEnv *e, jclass c, jlong h) {
    vosk_recognizer_free((void *)(intptr_t)h);
}
