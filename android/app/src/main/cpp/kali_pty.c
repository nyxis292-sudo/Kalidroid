#define _XOPEN_SOURCE 600
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static char **jstring_array_to_c(JNIEnv *env, jobjectArray arr, int *out_len) {
    jsize len = (*env)->GetArrayLength(env, arr);
    char **res = (char **)calloc((size_t)len + 1, sizeof(char *));
    if (!res) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
        res[i] = utf ? strdup(utf) : strdup("");
        if (utf) (*env)->ReleaseStringUTFChars(env, s, utf);
        (*env)->DeleteLocalRef(env, s);
    }
    res[len] = NULL;
    if (out_len) *out_len = (int)len;
    return res;
}

static void free_c_array(char **arr) {
    if (!arr) return;
    for (int i = 0; arr[i] != NULL; i++) {
        free(arr[i]);
    }
    free(arr);
}

JNIEXPORT jintArray JNICALL
Java_com_kalidroid_app_KaliPty_startProcess(
    JNIEnv *env,
    jobject thiz,
    jstring cmd,
    jobjectArray args,
    jobjectArray envVars,
    jstring cwd,
    jint cols,
    jint rows
) {
    (void)thiz;
    const char *c_cmd = (*env)->GetStringUTFChars(env, cmd, NULL);
    const char *c_cwd = (*env)->GetStringUTFChars(env, cwd, NULL);
    char **c_args = jstring_array_to_c(env, args, NULL);
    char **c_env = jstring_array_to_c(env, envVars, NULL);

    int master_fd = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (master_fd < 0 || grantpt(master_fd) != 0 || unlockpt(master_fd) != 0) {
        if (master_fd >= 0) close(master_fd);
        (*env)->ReleaseStringUTFChars(env, cmd, c_cmd);
        (*env)->ReleaseStringUTFChars(env, cwd, c_cwd);
        free_c_array(c_args);
        free_c_array(c_env);
        return NULL;
    }

    char slave_name[128];
    if (ptsname_r(master_fd, slave_name, sizeof(slave_name)) != 0) {
        close(master_fd);
        (*env)->ReleaseStringUTFChars(env, cmd, c_cmd);
        (*env)->ReleaseStringUTFChars(env, cwd, c_cwd);
        free_c_array(c_args);
        free_c_array(c_env);
        return NULL;
    }

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ioctl(master_fd, TIOCSWINSZ, &ws);

    pid_t pid = fork();
    if (pid < 0) {
        close(master_fd);
        (*env)->ReleaseStringUTFChars(env, cmd, c_cmd);
        (*env)->ReleaseStringUTFChars(env, cwd, c_cwd);
        free_c_array(c_args);
        free_c_array(c_env);
        return NULL;
    }

    if (pid == 0) {
        close(master_fd);
        setsid();

        int slave_fd = open(slave_name, O_RDWR);
        if (slave_fd < 0) _exit(126);

        ioctl(slave_fd, TIOCSCTTY, 0);
        struct termios tios;
        if (tcgetattr(slave_fd, &tios) == 0) {
            tios.c_iflag |= IUTF8;
            tcsetattr(slave_fd, TCSANOW, &tios);
        }

        dup2(slave_fd, STDIN_FILENO);
        dup2(slave_fd, STDOUT_FILENO);
        dup2(slave_fd, STDERR_FILENO);
        if (slave_fd > STDERR_FILENO) close(slave_fd);

        if (c_cwd && c_cwd[0] != '\0') {
            chdir(c_cwd);
        }

        execve(c_cmd, c_args, c_env);
        _exit(127);
    }

    (*env)->ReleaseStringUTFChars(env, cmd, c_cmd);
    (*env)->ReleaseStringUTFChars(env, cwd, c_cwd);
    free_c_array(c_args);
    free_c_array(c_env);

    jintArray out = (*env)->NewIntArray(env, 2);
    jint vals[2] = { (jint)pid, (jint)master_fd };
    (*env)->SetIntArrayRegion(env, out, 0, 2, vals);
    return out;
}

JNIEXPORT void JNICALL
Java_com_kalidroid_app_KaliPty_setWindowSize(
    JNIEnv *env,
    jobject thiz,
    jint masterFd,
    jint cols,
    jint rows
) {
    (void)env;
    (void)thiz;
    if (masterFd < 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ioctl(masterFd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_com_kalidroid_app_KaliPty_readFd(
    JNIEnv *env,
    jobject thiz,
    jint masterFd,
    jbyteArray buf
) {
    (void)thiz;
    jsize len = (*env)->GetArrayLength(env, buf);
    jbyte *cbuf = (*env)->GetByteArrayElements(env, buf, NULL);
    ssize_t n = read(masterFd, cbuf, (size_t)len);
    int err = errno;
    (*env)->ReleaseByteArrayElements(env, buf, cbuf, 0);
    if (n < 0) {
        if (err == EAGAIN || err == EINTR) return 0;
        return -1;
    }
    return (jint)n;
}

JNIEXPORT jint JNICALL
Java_com_kalidroid_app_KaliPty_writeFd(
    JNIEnv *env,
    jobject thiz,
    jint masterFd,
    jbyteArray data,
    jint length
) {
    (void)thiz;
    jbyte *cdata = (*env)->GetByteArrayElements(env, data, NULL);
    ssize_t n = write(masterFd, cdata, (size_t)length);
    (*env)->ReleaseByteArrayElements(env, data, cdata, JNI_ABORT);
    return (jint)n;
}

JNIEXPORT jint JNICALL
Java_com_kalidroid_app_KaliPty_waitFor(
    JNIEnv *env,
    jobject thiz,
    jint pid
) {
    (void)env;
    (void)thiz;
    int status = 0;
    if (waitpid((pid_t)pid, &status, 0) < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_kalidroid_app_KaliPty_closeSession(
    JNIEnv *env,
    jobject thiz,
    jint pid,
    jint masterFd
) {
    (void)env;
    (void)thiz;
    if (masterFd >= 0) close(masterFd);
    if (pid > 0) {
        kill(-pid, SIGHUP);
        kill(pid, SIGTERM);
        waitpid((pid_t)pid, NULL, WNOHANG);
    }
}
