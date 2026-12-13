#pragma once

#include <sys/types.h>

// All inputs are borrowed. Only the receiver owns the descriptor installed by SCM_RIGHTS.
int tl_transfer_once(int listener, int fd, pid_t expected_pid, int timeout_ms);
// Private socketpair, no listening endpoint. Caller owns the returned descriptor.
int tl_local_copy(int fd);
