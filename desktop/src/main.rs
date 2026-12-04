use enigo::{Axis, Button, Coordinate, Direction, Enigo, Mouse, Settings};
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const TCP_PORT: u16 = 7878;
const DISC_PORT: u16 = 7879;

fn main() {
    let pin = format!(
        "{:04}",
        SystemTime::now().duration_since(UNIX_EPOCH).unwrap().subsec_nanos() % 10000
    );
    println!("AirPad PIN: {pin}");
    println!("TCP {TCP_PORT} (Wi-Fi, or USB via adb reverse - done automatically)");

    // LAN discovery: phone broadcasts DISCOVER, we answer HERE.
    thread::spawn(|| {
        let s = UdpSocket::bind(("0.0.0.0", DISC_PORT)).expect("udp bind");
        let mut buf = [0u8; 32];
        loop {
            if let Ok((n, from)) = s.recv_from(&mut buf) {
                if &buf[..n] == b"DISCOVER" {
                    let _ = s.send_to(b"HERE", from);
                }
            }
        }
    });

    // USB mode: keep `adb reverse` alive so phone can reach 127.0.0.1:7878.
    thread::spawn(|| loop {
        let _ = Command::new("adb")
            .args(["reverse", &format!("tcp:{TCP_PORT}"), &format!("tcp:{TCP_PORT}")])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
        thread::sleep(Duration::from_secs(5));
    });

    let listener = TcpListener::bind(("0.0.0.0", TCP_PORT)).expect("tcp bind");
    for stream in listener.incoming().flatten() {
        let pin = pin.clone();
        thread::spawn(move || handle(stream, &pin));
    }
}

fn btn(c: &str) -> Button {
    match c {
        "r" => Button::Right,
        "m" => Button::Middle,
        _ => Button::Left,
    }
}

fn handle(stream: TcpStream, pin: &str) {
    let _ = stream.set_nodelay(true);
    let mut w = stream.try_clone().unwrap();
    let mut lines = BufReader::new(stream).lines();
    match lines.next() {
        Some(Ok(l)) if l == format!("HELLO {pin}") => {
            let _ = w.write_all(b"OK\n");
        }
        _ => {
            let _ = w.write_all(b"NO\n");
            return;
        }
    }
    println!("client connected");
    let mut e = Enigo::new(&Settings::default()).unwrap();
    for line in lines.flatten() {
        let p: Vec<&str> = line.split(' ').collect();
        match p.as_slice() {
            ["M", x, y] => {
                if let (Ok(x), Ok(y)) = (x.parse(), y.parse()) {
                    let _ = e.move_mouse(x, y, Coordinate::Rel);
                }
            }
            ["S", _, y] => {
                if let Ok(y) = y.parse() {
                    let _ = e.scroll(y, Axis::Vertical);
                }
            }
            ["D", b, s] => {
                let d = if *s == "d" { Direction::Press } else { Direction::Release };
                let _ = e.button(btn(b), d);
            }
            ["C", b] => {
                let _ = e.button(btn(b), Direction::Click);
            }
            _ => {}
        }
    }
    println!("client disconnected");
}
