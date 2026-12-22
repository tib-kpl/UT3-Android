/**
 ******************************************************************************
 * Xenia : Xbox 360 Emulator Research Project                                 *
 ******************************************************************************
 * Copyright 2013 Ben Vanik. All rights reserved.                             *
 * Released under the BSD license - see LICENSE in the root for more details. *
 ******************************************************************************
 *
 * @modified    Tom Clay, 2026 - Adapted for ReXGlue runtime
 */

#include <cstring>

#include <rex/kernel/xam/module.h>
#include <rex/platform.h>
#include <rex/system/kernel_state.h>
#include <rex/system/xsocket.h>
// #include <rex/system/xnet.h>

#include <rex/logging.h>
#include <rex/net/socket.h>

// Standard socket types used by Xbox API emulation
#if REX_PLATFORM_WIN32
#include <WinSock2.h>

#include <WS2tcpip.h>
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <sys/socket.h>
#endif

namespace rex::system {

#if !REX_PLATFORM_WIN32
namespace {
// The game speaks Winsock: its socket levels and option numbers are not Linux's.
bool TranslateSocketOption(uint32_t level, uint32_t name, int* native_level, int* native_name,
                           bool* is_timeout) {
  *is_timeout = false;
  if (level == 0xFFFF) {
    *native_level = SOL_SOCKET;
    switch (name) {
      case 0x0004: *native_name = SO_REUSEADDR; return true;
      case 0x0008: *native_name = SO_KEEPALIVE; return true;
      case 0x0020: *native_name = SO_BROADCAST; return true;
      case 0x0080: *native_name = SO_LINGER; return true;
      case 0x1001: *native_name = SO_SNDBUF; return true;
      case 0x1002: *native_name = SO_RCVBUF; return true;
      case 0x1005: *native_name = SO_SNDTIMEO; *is_timeout = true; return true;
      case 0x1006: *native_name = SO_RCVTIMEO; *is_timeout = true; return true;
      case 0x1007: *native_name = SO_ERROR; return true;
      case 0x1008: *native_name = SO_TYPE; return true;
      default: return false;
    }
  }
  if (level == 6 /*IPPROTO_TCP*/ && name == 1 /*TCP_NODELAY*/) {
    *native_level = IPPROTO_TCP;
    *native_name = 1;
    return true;
  }
  return false;
}
}  // namespace
#endif

XSocket::XSocket(KernelState* kernel_state) : XObject(kernel_state, kObjectType) {}

XSocket::XSocket(KernelState* kernel_state, uint64_t native_handle)
    : XObject(kernel_state, kObjectType), native_handle_(native_handle) {}

XSocket::~XSocket() {
  Close();
}

X_STATUS XSocket::Initialize(AddressFamily af, Type type, Protocol proto) {
  af_ = af;
  type_ = type;
  proto_ = proto;

  if (proto == Protocol::X_IPPROTO_VDP) {
    // VDP is a layer on top of UDP.
    proto = Protocol::X_IPPROTO_UDP;
  }

  native_handle_ = socket(af, type, proto);
  if (native_handle_ == -1) {
    return X_STATUS_UNSUCCESSFUL;
  }

  return X_STATUS_SUCCESS;
}

X_STATUS XSocket::Close() {
  int ret = rex::net::socket_close(native_handle_);
  if (ret != 0) {
    return X_STATUS_UNSUCCESSFUL;
  }

  return X_STATUS_SUCCESS;
}

X_STATUS XSocket::SetOption(uint32_t level, uint32_t optname, void* optval_ptr, uint32_t optlen) {
  if (level == 0xFFFF && (optname == 0x5801 || optname == 0x5802)) {
    // Disable socket encryption
    secure_ = false;
    return X_STATUS_SUCCESS;
  }

#if REX_PLATFORM_WIN32
  int ret = setsockopt(native_handle_, level, optname, (char*)optval_ptr, optlen);
#else
  int native_level = 0, native_name = 0;
  bool is_timeout = false;
  if (!TranslateSocketOption(level, optname, &native_level, &native_name, &is_timeout)) {
    // An option this host has no equivalent of: accept it, the game only tunes.
    return X_STATUS_SUCCESS;
  }
  int ret;
  if (is_timeout && optlen >= 4) {
    // Winsock: milliseconds in a big-endian DWORD; here a timeval.
    const uint32_t ms = rex::byte_swap(*reinterpret_cast<uint32_t*>(optval_ptr));
    timeval tv = {static_cast<time_t>(ms / 1000), static_cast<suseconds_t>((ms % 1000) * 1000)};
    ret = setsockopt(native_handle_, native_level, native_name, &tv, sizeof(tv));
  } else if (optlen == 4) {
    // Integer options are big-endian in guest memory.
    int value = static_cast<int>(rex::byte_swap(*reinterpret_cast<uint32_t*>(optval_ptr)));
    if (native_name == SO_RCVBUF || native_name == SO_SNDBUF) {
      // The console's networking stack has its own buffer sizes (and 0 means its default):
      // a tiny or zero Linux buffer would drop nearly every datagram.
      if (value < 262144) {
        value = 262144;
      }
    }
    ret = setsockopt(native_handle_, native_level, native_name, &value, sizeof(value));
  } else {
    ret = setsockopt(native_handle_, native_level, native_name, optval_ptr, optlen);
  }
#endif
  if (ret < 0) {
    // TODO: WSAGetLastError()
    return X_STATUS_UNSUCCESSFUL;
  }

  // SO_BROADCAST
  if (level == 0xFFFF && optname == 0x0020) {
    broadcast_socket_ = true;
  }

  return X_STATUS_SUCCESS;
}

int XSocket::GetOption(uint32_t level, uint32_t optname, uint8_t* optval_ptr, uint32_t* optlen) {
#if REX_PLATFORM_WIN32
  int len = static_cast<int>(*optlen);
  int ret = getsockopt(native_handle_, level, optname, reinterpret_cast<char*>(optval_ptr), &len);
  *optlen = len;
  return ret;
#else
  int native_level = 0, native_name = 0;
  bool is_timeout = false;
  if (!TranslateSocketOption(level, optname, &native_level, &native_name, &is_timeout) ||
      is_timeout || *optlen < 4) {
    return -1;
  }
  int value = 0;
  socklen_t len = sizeof(value);
  int ret = getsockopt(native_handle_, native_level, native_name, &value, &len);
  if (ret == 0) {
    *reinterpret_cast<uint32_t*>(optval_ptr) = rex::byte_swap(static_cast<uint32_t>(value));
    *optlen = 4;
  }
  return ret;
#endif
}

int XSocket::GetName(N_XSOCKADDR_IN* out) {
  sockaddr_in native = {};
  socklen_t len = sizeof(native);
  int ret = getsockname(native_handle_, reinterpret_cast<sockaddr*>(&native), &len);
  if (ret == 0) {
    out->sin_family = native.sin_family;
    // Network order already: keep the bytes.
    std::memcpy(&out->sin_port, &native.sin_port, 2);
    std::memcpy(&out->sin_addr, &native.sin_addr.s_addr, 4);
    std::memset(out->x_sin_zero, 0, sizeof(out->x_sin_zero));
  }
  return ret;
}

X_STATUS XSocket::IOControl(uint32_t cmd, uint8_t* arg_ptr) {
  int ret = rex::net::socket_ioctl(native_handle_, cmd, arg_ptr);
  if (ret < 0) {
    // TODO: Get last error
    return X_STATUS_UNSUCCESSFUL;
  }

  return X_STATUS_SUCCESS;
}

X_STATUS XSocket::Connect(N_XSOCKADDR* name, int name_len) {
  int ret = connect(native_handle_, (sockaddr*)name, name_len);
  if (ret < 0) {
    return X_STATUS_UNSUCCESSFUL;
  }

  return X_STATUS_SUCCESS;
}

X_STATUS XSocket::Bind(N_XSOCKADDR_IN* name, int name_len) {
  int ret = bind(native_handle_, (sockaddr*)name, name_len);
  if (ret < 0) {
    return X_STATUS_UNSUCCESSFUL;
  }

  bound_ = true;
  bound_port_ = name->sin_port;

  return X_STATUS_SUCCESS;
}

X_STATUS XSocket::Listen(int backlog) {
  int ret = listen(native_handle_, backlog);
  if (ret < 0) {
    return X_STATUS_UNSUCCESSFUL;
  }

  return X_STATUS_SUCCESS;
}

object_ref<XSocket> XSocket::Accept(N_XSOCKADDR* name, int* name_len) {
  sockaddr n_sockaddr;
  socklen_t n_name_len = sizeof(sockaddr);
  uintptr_t ret = accept(native_handle_, &n_sockaddr, &n_name_len);
  if (ret == -1) {
    std::memset(name, 0, *name_len);
    *name_len = 0;
    return nullptr;
  }

  std::memcpy(name, &n_sockaddr, n_name_len);
  *name_len = n_name_len;

  // Create a kernel object to represent the new socket, and copy parameters
  // over.
  auto socket = object_ref<XSocket>(new XSocket(kernel_state_, ret));
  socket->af_ = af_;
  socket->type_ = type_;
  socket->proto_ = proto_;

  return socket;
}

int XSocket::Shutdown(int how) {
  return shutdown(native_handle_, how);
}

int XSocket::Recv(uint8_t* buf, uint32_t buf_len, uint32_t flags) {
  return recv(native_handle_, reinterpret_cast<char*>(buf), buf_len, flags);
}

int XSocket::RecvFrom(uint8_t* buf, uint32_t buf_len, uint32_t flags, N_XSOCKADDR_IN* from,
                      uint32_t* from_len) {
  // Pop from secure packets first
  // TODO(DrChat): Enable when I commit XNet
  /*
  {
    std::lock_guard<std::mutex> lock(incoming_packet_mutex_);
    if (incoming_packets_.size()) {
      packet* pkt = (packet*)incoming_packets_.front();
      int data_len = pkt->data_len;
      std::memcpy(buf, pkt->data, std::min((uint32_t)pkt->data_len, buf_len));

      from->sin_family = 2;
      from->sin_addr = pkt->src_ip;
      from->sin_port = pkt->src_port;

      incoming_packets_.pop();
      uint8_t* pkt_ui8 = (uint8_t*)pkt;
      delete[] pkt_ui8;

      return data_len;
    }
  }
  */

  sockaddr_in nfrom;
  socklen_t nfromlen = sizeof(sockaddr_in);
  int ret = recvfrom(native_handle_, reinterpret_cast<char*>(buf), buf_len, flags,
                     (sockaddr*)&nfrom, &nfromlen);
  if (from) {
    from->sin_family = nfrom.sin_family;
    from->sin_addr = ntohl(nfrom.sin_addr.s_addr);  // BE <- BE
    // The port is network order already: keep its bytes (assigning the 16-bit value to a
    // big-endian field would swap them, and the game would answer to the wrong port).
    std::memcpy(&from->sin_port, &nfrom.sin_port, sizeof(nfrom.sin_port));
    std::memset(from->x_sin_zero, 0, sizeof(from->x_sin_zero));
  }

  if (from_len) {
    *from_len = nfromlen;
  }

  return ret;
}

int XSocket::Send(const uint8_t* buf, uint32_t buf_len, uint32_t flags) {
  return send(native_handle_, reinterpret_cast<const char*>(buf), buf_len, flags);
}

int XSocket::SendTo(uint8_t* buf, uint32_t buf_len, uint32_t flags, N_XSOCKADDR_IN* to,
                    uint32_t to_len) {
  // Send 2 copies of the packet: One to XNet (for network security) and an
  // unencrypted copy for other Xenia hosts.
  // TODO(DrChat): Enable when I commit XNet.
  /*
  auto xam = kernel_state()->GetKernelModule<xam::XamModule>("xam.xex");
  auto xnet = xam->xnet();
  if (xnet) {
    xnet->SendPacket(this, to, buf, buf_len);
  }
  */

  // N_XSOCKADDR_IN keeps the port and address as the bytes the game wrote, which is
  // network order: the same bytes the host expects.
  sockaddr_in nto = {};
  static_assert(sizeof(N_XSOCKADDR_IN) == sizeof(sockaddr_in), "sockaddr layouts differ");
  if (to) {
    std::memcpy(&nto, to, sizeof(nto));
  }

  return sendto(native_handle_, reinterpret_cast<char*>(buf), buf_len, flags,
                to ? (sockaddr*)&nto : nullptr, to ? sizeof(nto) : 0);
}

bool XSocket::QueuePacket(uint32_t src_ip, uint16_t src_port, const uint8_t* buf, size_t len) {
  packet* pkt = reinterpret_cast<packet*>(new uint8_t[sizeof(packet) + len]);
  pkt->src_ip = src_ip;
  pkt->src_port = src_port;

  pkt->data_len = (uint16_t)len;
  std::memcpy(pkt->data, buf, len);

  std::lock_guard<std::mutex> lock(incoming_packet_mutex_);
  incoming_packets_.push((uint8_t*)pkt);

  // TODO: Limit on number of incoming packets?
  return true;
}

}  // namespace rex::system
