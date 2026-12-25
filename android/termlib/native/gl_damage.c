// EGL_KHR_partial_update and EGL_KHR_swap_buffers_with_damage for the GL terminal renderer
// (TerminalGlRenderer.kt, TerminalGlDamageCalls), which `android.opengl` doesn't expose. Rects are
// x, y, w, h with a bottom-left origin, as EGL takes them, on the current context's draw surface.
#include <jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>

static PFNEGLSETDAMAGEREGIONKHRPROC set_damage;
static PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC swap_with_damage;

JNIEXPORT jboolean JNICALL
Java_com_tntmux_terminal_gl_TerminalGlDamageCalls_init(JNIEnv *env, jclass type) {
    set_damage = (PFNEGLSETDAMAGEREGIONKHRPROC) eglGetProcAddress("eglSetDamageRegionKHR");
    swap_with_damage = (PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC) eglGetProcAddress("eglSwapBuffersWithDamageKHR");
    return set_damage != NULL && swap_with_damage != NULL;
}

JNIEXPORT jboolean JNICALL
Java_com_tntmux_terminal_gl_TerminalGlDamageCalls_setDamage(JNIEnv *env, jclass type, jintArray rects, jint count) {
    jint *r = (*env)->GetIntArrayElements(env, rects, NULL);
    EGLBoolean ok = set_damage(eglGetCurrentDisplay(), eglGetCurrentSurface(EGL_DRAW), (EGLint *) r, count);
    (*env)->ReleaseIntArrayElements(env, rects, r, JNI_ABORT);
    return ok == EGL_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_tntmux_terminal_gl_TerminalGlDamageCalls_swap(JNIEnv *env, jclass type, jintArray rects, jint count) {
    jint *r = (*env)->GetIntArrayElements(env, rects, NULL);
    EGLBoolean ok = swap_with_damage(eglGetCurrentDisplay(), eglGetCurrentSurface(EGL_DRAW), (EGLint *) r, count);
    (*env)->ReleaseIntArrayElements(env, rects, r, JNI_ABORT);
    return ok == EGL_TRUE;
}
