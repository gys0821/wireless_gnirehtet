// Exercise the exported client API, using the 10.0.2.2 test route from
// tests/host/relay_smoke.py. Only this test bypasses the Swift peer filter.
use super::wgni_relay_open;
use std::io::{Read, Write};
use std::net::{Shutdown, TcpListener, UdpSocket};
use std::os::unix::io::FromRawFd;
use std::os::unix::net::UnixStream;
use std::time::Duration;

const TIMEOUT: Duration = Duration::from_secs(3);
const ADDRESSES: [u8; 8] = [10, 0, 0, 2, 10, 0, 2, 2];

fn tunnel() -> UnixStream {
    let fd = wgni_relay_open();
    assert!(fd >= 0);
    // SAFETY: the API transfers ownership of an AF_UNIX stream on success.
    let mut s = unsafe { UnixStream::from_raw_fd(fd) };
    s.set_read_timeout(Some(TIMEOUT)).unwrap();
    s.set_write_timeout(Some(TIMEOUT)).unwrap();
    let mut id = [0xff; 4];
    s.read_exact(&mut id).unwrap();
    assert_eq!(id, [0; 4]); // A fresh relay for every sharing session.
    s
}

fn checksum(bytes: &[u8]) -> [u8; 2] {
    let mut total: u32 = bytes
        .chunks(2)
        .map(|b| u16::from_be_bytes([b[0], *b.get(1).unwrap_or(&0)]) as u32)
        .sum();
    while total >> 16 != 0 {
        total = (total & 65535) + (total >> 16);
    }
    (!(total as u16)).to_be_bytes()
}

fn packet(proto: u8, port: u16, payload: &[u8], tcp: Option<(u32, u32, u8)>) -> Vec<u8> {
    let mut segment = Vec::from(33441u16.to_be_bytes());
    segment.extend(port.to_be_bytes());
    if let Some((seq, ack, flags)) = tcp {
        segment.extend(seq.to_be_bytes());
        segment.extend(ack.to_be_bytes());
        segment.extend([80, flags, 128, 0, 0, 0, 0, 0]);
    } else {
        segment.extend((8 + payload.len() as u16).to_be_bytes());
        segment.extend([0, 0]);
    }
    segment.extend(payload);
    let size = segment.len() as u16;
    if tcp.is_some() {
        let mut pseudo = ADDRESSES.to_vec();
        pseudo.extend([0, proto]);
        pseudo.extend(size.to_be_bytes());
        pseudo.extend(&segment);
        segment[16..18].copy_from_slice(&checksum(&pseudo));
    }
    let mut ip = vec![0x45, 0];
    ip.extend((20 + size).to_be_bytes());
    ip.extend([0, 7, 0, 0, 64, proto, 0, 0]);
    ip.extend(ADDRESSES);
    let check = checksum(&ip);
    ip[10..12].copy_from_slice(&check);
    ip.extend(segment);
    ip
}

fn response(tunnel: &mut UnixStream, proto: u8) -> Vec<u8> {
    let mut ip = [0; 20];
    tunnel.read_exact(&mut ip).unwrap();
    assert_eq!(ip[9], proto);
    assert_eq!(&ip[12..16], &ADDRESSES[4..]);
    assert_eq!(&ip[16..20], &ADDRESSES[..4]);
    assert_eq!(checksum(&ip), [0, 0]);
    let size = u16::from_be_bytes([ip[2], ip[3]]) as usize;
    if proto == 6 {
        assert!(size <= 1500);
    }
    let mut bytes = vec![0; size - 20];
    tunnel.read_exact(&mut bytes).unwrap();
    bytes
}

#[test]
fn udp_round_trip() {
    let mut s = tunnel();
    let udp = UdpSocket::bind(("127.0.0.1", 0)).unwrap();
    udp.set_read_timeout(Some(TIMEOUT)).unwrap();
    let port = udp.local_addr().unwrap().port();
    let msg = b"wgni-test-udp";
    let frame = packet(17, port, msg, None);
    s.write_all(&frame[..7]).unwrap();
    s.write_all(&frame[7..]).unwrap();
    let mut buf = [0u8; 512];
    let (size, client) = udp.recv_from(&mut buf).unwrap();
    assert_eq!(&buf[..size], msg);
    udp.send_to(msg, client).unwrap();
    assert_eq!(&response(&mut s, 17)[8..], msg);
}

#[test]
fn tcp_round_trip_and_stop() {
    let mut s = tunnel();
    let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    s.write_all(&packet(6, port, &[], Some((100, 0, 2)))).unwrap();
    let syn = response(&mut s, 6);
    assert_eq!(syn[13] & 18, 18);
    assert_eq!(&syn[8..12], &101u32.to_be_bytes());
    let ack = u32::from_be_bytes(syn[4..8].try_into().unwrap()).wrapping_add(1);
    listener.set_nonblocking(true).unwrap();
    let (mut server, _) = listener.accept().unwrap();
    server.set_nonblocking(false).unwrap();
    server.set_read_timeout(Some(TIMEOUT)).unwrap();
    let msg = b"wgni-test-tcp";
    s.write_all(&packet(6, port, &[], Some((101, ack, 16)))).unwrap();
    s.write_all(&packet(6, port, msg, Some((101, ack, 24)))).unwrap();
    let mut bytes = [0; 13];
    server.read_exact(&mut bytes).unwrap();
    assert_eq!(&bytes, msg);
    let download = vec![42; 4096];
    server.write_all(&download).unwrap();
    let mut received = Vec::new();
    while received.len() < download.len() {
        let segment = response(&mut s, 6);
        received.extend_from_slice(&segment[(segment[12] >> 4) as usize * 4..]);
    }
    assert_eq!(received, download);
    // Ending the tunnel without a TCP FIN must still tear down the live flow.
    s.shutdown(Shutdown::Both).unwrap();
    assert_eq!(server.read(&mut bytes).unwrap(), 0);
    drop(tunnel()); // A new session is independent of the old router.
}
