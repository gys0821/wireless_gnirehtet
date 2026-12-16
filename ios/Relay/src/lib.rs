// The build script exports gnirehtet's relay modules at a pinned commit.
// Each file descriptor has a dedicated client, selector and router.
#[path = "../build/src/mod.rs"]
mod relay;

use mio::Events;
use relay::{Client, Selector, IDLE_TIMEOUT_SECONDS};
use std::cell::Cell;
use std::io;
use std::net::{SocketAddr, SocketAddrV4};
use std::os::unix::io::{AsRawFd, IntoRawFd};
use std::os::unix::net::UnixStream;
use std::rc::Rc;
use std::time::{Duration, Instant};

#[no_mangle]
pub extern "C" fn wgni_relay_open() -> i32 {
    // A Rust panic must never unwind across a Swift call. The worker thread
    // owns the other endpoint, so any worker error is observed as EOF.
    std::panic::catch_unwind(|| open().map(IntoRawFd::into_raw_fd).unwrap_or(-1)).unwrap_or(-1)
}

fn open() -> io::Result<UnixStream> {
    let (app, worker) = UnixStream::pair()?;
    no_sigpipe(&app)?;
    no_sigpipe(&worker)?;
    worker.set_nonblocking(true)?;
    std::thread::Builder::new()
        .name("wgni-gnirehtet".into())
        .spawn(move || {
            let _ = run(worker);
        })?;
    Ok(app)
}

fn run(stream: UnixStream) -> io::Result<()> {
    let mut selector = Selector::create()?;
    let finished = Rc::new(Cell::new(false));
    let signal = finished.clone();
    let on_close = Box::new(move |_: &Client| signal.set(true));
    let client = Client::create(0, &mut selector, stream, on_close)?;
    let mut events = Events::with_capacity(1024);
    let mut deadline = Instant::now() + Duration::from_secs(IDLE_TIMEOUT_SECONDS);
    while !finished.get() {
        let timeout = deadline.saturating_duration_since(Instant::now());
        match selector.poll(&mut events, Some(timeout)) {
            Ok(_) => selector.run_handlers(&events),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
        if Instant::now() >= deadline && !finished.get() {
            client.borrow_mut().clean_expired_connections(&mut selector);
            deadline = Instant::now() + Duration::from_secs(60);
        }
    }
    Ok(())
}

// Block SIGPIPE per socket, never by changing the application's signal disposition.
#[cfg(target_vendor = "apple")]
fn no_sigpipe(socket: &impl AsRawFd) -> io::Result<()> {
    let value: libc::c_int = 1;
    // SAFETY: socket stays open throughout the call and value has the requested length.
    let rc = unsafe {
        libc::setsockopt(
            socket.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_NOSIGPIPE,
            (&value as *const libc::c_int).cast(),
            std::mem::size_of_val(&value) as libc::socklen_t,
        )
    };
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

#[cfg(not(target_vendor = "apple"))]
fn no_sigpipe(_: &impl AsRawFd) -> io::Result<()> {
    Ok(())
}

// The tunnel always carries IPv4. For IPv6-only cellular networks, let
// Darwin synthesize the destination using its actual NAT64 prefix. Rust's
// ToSocketAddrs would short-circuit a numeric IPv4 literal before getaddrinfo.
#[cfg(target_vendor = "apple")]
fn destination(ipv4: SocketAddrV4, socket_type: libc::c_int) -> SocketAddr {
    use std::ffi::CString;
    use std::mem;
    use std::net::{Ipv6Addr, SocketAddrV6};
    use std::ptr;

    let host = CString::new(ipv4.ip().to_string()).expect("IPv4 address has no NUL");
    let mut result = ptr::null_mut();
    let mut dest = SocketAddr::V4(ipv4);
    // SAFETY: getaddrinfo initializes the list. Read only a complete sockaddr_in6
    // before freeing it. All temporary pointers remain valid throughout the call.
    unsafe {
        let mut hints: libc::addrinfo = mem::zeroed();
        hints.ai_family = libc::AF_UNSPEC;
        hints.ai_socktype = socket_type;
        if libc::getaddrinfo(host.as_ptr(), ptr::null(), &hints, &mut result) == 0
            && !result.is_null()
        {
            let first = &*result;
            if first.ai_family == libc::AF_INET6
                && !first.ai_addr.is_null()
                && first.ai_addrlen as usize >= mem::size_of::<libc::sockaddr_in6>()
            {
                let addr = &*first.ai_addr.cast::<libc::sockaddr_in6>();
                dest = SocketAddr::V6(SocketAddrV6::new(
                    Ipv6Addr::from(addr.sin6_addr.s6_addr),
                    ipv4.port(),
                    0,
                    addr.sin6_scope_id,
                ));
            }
            libc::freeaddrinfo(result);
        }
    }
    dest
}

#[cfg(not(target_vendor = "apple"))]
fn destination(ipv4: SocketAddrV4, _: libc::c_int) -> SocketAddr {
    ipv4.into()
}

#[cfg(test)]
mod tests;
