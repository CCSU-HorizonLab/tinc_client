#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

static void fail(JNIEnv *env, const char *message) {
    jclass exception = (*env)->FindClass(env, "java/io/IOException");
    if(exception) (*env)->ThrowNew(env, exception, message);
}

// Borrow the service-owned FD. Never read packets or close the original descriptor.
JNIEXPORT void JNICALL
Java_com_tinclink_android_vpn_NativeTunBridge_verifyTun(JNIEnv *env, jobject self, jint fd) {
    (void)self;
    int duplicate = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if(duplicate < 0) {
        fail(env, "Cannot duplicate TUN descriptor");
        return;
    }
    struct ifreq info;
    memset(&info, 0, sizeof(info));
    int result = ioctl(duplicate, TUNGETIFF, &info);
    // Never retry close after EINTR: the descriptor may already have been released.
    close(duplicate);
    if(result < 0 || !(info.ifr_flags & IFF_TUN) || !(info.ifr_flags & IFF_NO_PI)) {
        fail(env, "Descriptor is not an Android raw-IP TUN");
    }
}

JNIEXPORT void JNICALL
Java_com_tinclink_android_vpn_NativeTunBridge_verifySocketProtection(
    JNIEnv *env, jobject self, jobject service) {
    (void)self;
    jclass type = (*env)->GetObjectClass(env, service);
    if(!type) return;
    jmethodID protect = (*env)->GetMethodID(env, type, "protect", "(I)Z");
    (*env)->DeleteLocalRef(env, type);
    if(!protect) return;
    const int types[] = {SOCK_STREAM, SOCK_DGRAM};
    for(unsigned int i = 0; i < sizeof(types) / sizeof(types[0]); ++i) {
        int socket_fd = socket(AF_INET, types[i] | SOCK_CLOEXEC, 0);
        if(socket_fd < 0) {
            fail(env, "Cannot create transport test socket");
            return;
        }
        jboolean protected = (*env)->CallBooleanMethod(env, service, protect, socket_fd);
        close(socket_fd);
        if((*env)->ExceptionCheck(env)) return;
        if(!protected) {
            fail(env, "Android refused to protect the transport test socket");
            return;
        }
    }
}
