#ifndef WGNI_RELAY_H
#define WGNI_RELAY_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Opens a private gnirehtet v2.5.1 client stream. Returns a blocking socket
// owned by the caller, or -1 on failure. Read the four-byte client ID first.
// Send only validated, complete IPv4 packets. Strip all WGNI controls.
// shutdown(fd, SHUT_RDWR) wakes pending I/O. Close once both pumps have exited.
int32_t wgni_relay_open(void);

#ifdef __cplusplus
}
#endif

#endif
