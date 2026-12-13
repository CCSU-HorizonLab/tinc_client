// Linux host test: real AF_UNIX and SCM_RIGHTS, ordinary pipe in place of a TUN.
#define _GNU_SOURCE
#include "tun_handoff.h"

#include <assert.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

static int open_fds(void) {
    DIR *entries = opendir("/proc/self/fd");
    assert(entries);
    int count = 0;
    while(readdir(entries)) count++;
    closedir(entries);
    return count;
}

static void receive_copy(const struct sockaddr_un *address, socklen_t length, int allowed) {
    int client = socket(AF_UNIX, SOCK_STREAM, 0);
    assert(client >= 0);
    assert(connect(client, (const struct sockaddr *)address, length) == 0);
    char marker;
    struct iovec payload = {&marker, 1};
    union {
        struct cmsghdr align;
        char bytes[CMSG_SPACE(sizeof(int))];
    } control;
    struct msghdr message = {
        .msg_iov = &payload, .msg_iovlen = 1,
        .msg_control = control.bytes, .msg_controllen = sizeof(control.bytes),
    };
    ssize_t received = recvmsg(client, &message, 0);
    struct cmsghdr *header = CMSG_FIRSTHDR(&message);
    if(allowed) {
        assert(received == 1 && !(message.msg_flags & MSG_CTRUNC));
        assert(header && header->cmsg_level == SOL_SOCKET && header->cmsg_type == SCM_RIGHTS);
        assert(header->cmsg_len == CMSG_LEN(sizeof(int)) && !CMSG_NXTHDR(&message, header));
        int copy;
        memcpy(&copy, CMSG_DATA(header), sizeof(copy));
        assert(write(copy, "C", 1) == 1);
        close(copy);
    } else {
        assert(received == 0 && !header);
    }
    close(client);
}

static void child_transfer(int allowed) {
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    int n = snprintf(address.sun_path + 1, sizeof(address.sun_path) - 1,
                     "tinclink-test-%d-%d", getpid(), allowed);
    socklen_t length = offsetof(struct sockaddr_un, sun_path) + 1 + n;
    int listener = socket(AF_UNIX, SOCK_STREAM, 0);
    assert(listener >= 0);
    assert(bind(listener, (const struct sockaddr *)&address, length) == 0);
    assert(listen(listener, 1) == 0);
    int pipe_ends[2];
    assert(pipe(pipe_ends) == 0);
    assert(tl_transfer_once(listener, pipe_ends[1], getpid(), 10) == -1 && errno == ETIMEDOUT);
    pid_t child = fork();
    assert(child >= 0);
    if(child == 0) {
        alarm(5);
        close(listener);
        close(pipe_ends[0]);
        close(pipe_ends[1]);
        receive_copy(&address, length, allowed);
        _exit(0);
    }
    int result = tl_transfer_once(listener, pipe_ends[1], allowed ? child : getpid(), 3000);
    if(allowed) assert(result == 0);
    else assert(result == -1 && errno == EACCES);
    close(listener);
    int status;
    assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    // The parent's original must remain usable after the recipient closes its copy.
    assert(write(pipe_ends[1], "P", 1) == 1);
    close(pipe_ends[1]);
    char data[3] = {0};
    assert(read(pipe_ends[0], data, sizeof(data)) == (allowed ? 2 : 1));
    assert(strcmp(data, allowed ? "CP" : "P") == 0);
    close(pipe_ends[0]);
}

int main(void) {
    alarm(15);
    int baseline = open_fds();
    child_transfer(1);
    child_transfer(0);
    int source = open("/dev/null", O_RDONLY);
    assert(source >= 0);
    for(int i = 0; i < 128; i++) {
        int copy = tl_local_copy(source);
        assert(copy >= 0 && copy != source);
        assert(fcntl(copy, F_GETFD) == FD_CLOEXEC);
        close(copy);
        assert(tl_local_copy(-1) == -1);
    }
    close(source);
    assert(open_fds() == baseline);
    puts("PASS: child transfer, wrong PID refusal, timeout, original ownership, CLOEXEC, FD count");
}
