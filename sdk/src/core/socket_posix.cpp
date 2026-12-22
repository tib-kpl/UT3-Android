#include <rex/net/socket.h>
#include <rex/platform.h>

static_assert(REX_PLATFORM_LINUX || REX_PLATFORM_MAC, "This file is POSIX-only");

#include <fcntl.h>
#include <sys/ioctl.h>
#include <unistd.h>

namespace rex::net {

int socket_close(SocketHandle handle) {
  return close(static_cast<int>(handle));
}

int socket_ioctl(SocketHandle handle, uint32_t cmd, uint8_t* arg) {
  const int fd = static_cast<int>(handle);
  // The game passes Winsock commands and big-endian arguments.
  constexpr uint32_t kWinFIONBIO = 0x8004667E;
  constexpr uint32_t kWinFIONREAD = 0x4004667F;
  if (cmd == kWinFIONBIO) {
    const bool on = arg && (arg[0] | arg[1] | arg[2] | arg[3]) != 0;
    const int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) {
      return -1;
    }
    return fcntl(fd, F_SETFL, on ? (flags | O_NONBLOCK) : (flags & ~O_NONBLOCK));
  }
  if (cmd == kWinFIONREAD) {
    int pending = 0;
    if (ioctl(fd, FIONREAD, &pending) < 0) {
      return -1;
    }
    const uint32_t value = static_cast<uint32_t>(pending);
    arg[0] = uint8_t(value >> 24);
    arg[1] = uint8_t(value >> 16);
    arg[2] = uint8_t(value >> 8);
    arg[3] = uint8_t(value);
    return 0;
  }
  return -1;
}

}  // namespace rex::net
