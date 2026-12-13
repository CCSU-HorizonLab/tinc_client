#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "tun_handoff.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

union fd_control {
    struct cmsghdr align;
    unsigned char bytes[CMSG_SPACE(sizeof(int))];
};

static int tl_send_fd(int peer, int fd, pid_t expected_pid) {
    struct ucred actual = {0};
    socklen_t size = sizeof(actual);
    if(getsockopt(peer, SOL_SOCKET, SO_PEERCRED, &actual, &size) < 0) return -1;
    if(size != sizeof(actual) || expected_pid <= 0 ||
       actual.uid != geteuid() || actual.pid != expected_pid) {
        errno = EACCES;
        return -1;
    }

    // tinc's fd backend receives one payload byte and exactly one SCM_RIGHTS descriptor.
    unsigned char marker = 0;
    struct iovec payload = { .iov_base = &marker, .iov_len = 1 };
    union fd_control control = {0};
    struct msghdr message = {
        .msg_iov = &payload, .msg_iovlen = 1,
        .msg_control = control.bytes, .msg_controllen = sizeof(control.bytes),
    };
    struct cmsghdr *header = CMSG_FIRSTHDR(&message);
    header->cmsg_level = SOL_SOCKET;
    header->cmsg_type = SCM_RIGHTS;
    header->cmsg_len = CMSG_LEN(sizeof(fd));
    memcpy(CMSG_DATA(header), &fd, sizeof(fd));
    return sendmsg(peer, &message, MSG_NOSIGNAL | MSG_DONTWAIT) == 1 ? 0 : -1;
}

int tl_transfer_once(int listener, int fd, pid_t expected_pid, int timeout_ms) {
    if(timeout_ms < 0 || timeout_ms > 5000 || expected_pid <= 0) {
        errno = EINVAL;
        return -1;
    }
    // Dedicated one-shot listener. A disconnected peer must not make accept block after poll.
    int flags = fcntl(listener, F_GETFL);
    if(flags < 0 || fcntl(listener, F_SETFL, flags | O_NONBLOCK) < 0) return -1;
    struct pollfd waiting = { .fd = listener, .events = POLLIN };
    int ready = poll(&waiting, 1, timeout_ms);
    if(ready == 0) errno = ETIMEDOUT;
    if(ready <= 0) return -1;
    int peer = accept4(listener, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if(peer < 0) return -1;
    int result = tl_send_fd(peer, fd, expected_pid);
    int saved = errno;
    close(peer);
    errno = saved;
    return result;
}

int tl_local_copy(int fd) {
    int pair[2];
    if(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair) < 0) return -1;
    int copy = -1;
    if(tl_send_fd(pair[0], fd, getpid()) == 0) {
        // The only sender is the local function above. No outside peer can inject descriptors.
        unsigned char marker;
        struct iovec payload = { .iov_base = &marker, .iov_len = 1 };
        union fd_control control = {0};
        struct msghdr message = {
            .msg_iov = &payload, .msg_iovlen = 1,
            .msg_control = control.bytes, .msg_controllen = sizeof(control.bytes),
        };
        if(recvmsg(pair[1], &message, MSG_CMSG_CLOEXEC | MSG_DONTWAIT) == 1) {
            struct cmsghdr *header = CMSG_FIRSTHDR(&message);
            if(header && header->cmsg_level == SOL_SOCKET && header->cmsg_type == SCM_RIGHTS &&
               header->cmsg_len == CMSG_LEN(sizeof(copy))) {
                memcpy(&copy, CMSG_DATA(header), sizeof(copy));
            }
        }
    }
    close(pair[0]);
    close(pair[1]);
    return copy;
}
