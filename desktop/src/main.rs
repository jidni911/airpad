#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use enigo::{Axis, Button, Coordinate, Direction, Enigo, Mouse, Settings};
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::os::windows::process::CommandExt;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use tray_icon::menu::{CheckMenuItem, Menu, MenuEvent, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon, TrayIconBuilder};

const TCP_PORT: u16 = 7878;
const DISC_PORT: u16 = 7879;
const RUN_KEY: &str = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run";

struct State {
    pin: Mutex<String>,
    clients: AtomicUsize,
    paused: AtomicBool,
}

fn cmd(name: &str) -> Command {
    let mut c = Command::new(name);
    c.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    c.stdout(Stdio::null());
    c.stderr(Stdio::null());
    c
}

fn pin_path() -> PathBuf {
    let d = PathBuf::from(std::env::var("APPDATA").unwrap_or_else(|_| ".".into())).join("AirPad");
    let _ = std::fs::create_dir_all(&d);
    d.join("pin.txt")
}

fn new_pin() -> String {
    let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    format!("{:04}", (n ^ (n >> 17)) % 10000)
}

fn load_pin() -> String {
    std::fs::read_to_string(pin_path())
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| s.len() == 4)
        .unwrap_or_else(|| {
            let p = new_pin();
            let _ = std::fs::write(pin_path(), &p);
            p
        })
}

fn autostart_on() -> bool {
    cmd("reg").args(["query", RUN_KEY, "/v", "AirPad"]).status().map(|s| s.success()).unwrap_or(false)
}

fn set_autostart(on: bool) {
    if on {
        let exe = std::env::current_exe().unwrap();
        let _ = cmd("reg")
            .args(["add", RUN_KEY, "/v", "AirPad", "/d", &format!("\"{}\"", exe.display()), "/f"])
            .status();
    } else {
        let _ = cmd("reg").args(["delete", RUN_KEY, "/v", "AirPad", "/f"]).status();
    }
}

fn icon(on: bool) -> Icon {
    let (r, g, b) = if on { (46u8, 204u8, 113u8) } else { (120u8, 130u8, 140u8) };
    let mut px: Vec<u8> = Vec::with_capacity(32 * 32 * 4);
    for y in 0..32 {
        for x in 0..32 {
            let (dx, dy) = (x as f32 - 15.5, y as f32 - 15.5);
            if (dx * dx + dy * dy).sqrt() < 14.0 {
                px.extend([r, g, b, 255]);
            } else {
                px.extend([0, 0, 0, 0]);
            }
        }
    }
    Icon::from_rgba(px, 32, 32).unwrap()
}

fn main() {
    let st = Arc::new(State {
        pin: Mutex::new(load_pin()),
        clients: AtomicUsize::new(0),
        paused: AtomicBool::new(false),
    });

    // LAN discovery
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

    // USB mode: keep adb reverse alive
    thread::spawn(|| loop {
        let _ = cmd("adb")
            .args(["reverse", &format!("tcp:{TCP_PORT}"), &format!("tcp:{TCP_PORT}")])
            .status();
        thread::sleep(Duration::from_secs(5));
    });

    // TCP server
    let st2 = st.clone();
    thread::spawn(move || {
        let l = TcpListener::bind(("0.0.0.0", TCP_PORT)).expect("tcp bind (already running?)");
        for s in l.incoming().flatten() {
            let st = st2.clone();
            thread::spawn(move || handle(s, st));
        }
    });

    // Tray
    let menu = Menu::new();
    let status = MenuItem::new("starting...", false, None);
    let newpin = MenuItem::new("New PIN", true, None);
    let pause = CheckMenuItem::new("Pause input", true, false, None);
    let auto = CheckMenuItem::new("Start with Windows", true, autostart_on(), None);
    let quit = MenuItem::new("Quit", true, None);
    let _ = menu.append(&status);
    let _ = menu.append(&PredefinedMenuItem::separator());
    let _ = menu.append(&pause);
    let _ = menu.append(&newpin);
    let _ = menu.append(&auto);
    let _ = menu.append(&PredefinedMenuItem::separator());
    let _ = menu.append(&quit);

    let event_loop = EventLoopBuilder::new().build();
    let mut tray = Some(
        TrayIconBuilder::new()
            .with_menu(Box::new(menu))
            .with_tooltip("AirPad")
            .with_icon(icon(false))
            .build()
            .unwrap(),
    );
    let mut last_n = usize::MAX;
    let mut last_pin = String::new();

    event_loop.run(move |_, _, cf| {
        *cf = ControlFlow::WaitUntil(Instant::now() + Duration::from_millis(300));

        let n = st.clients.load(Ordering::Relaxed);
        let pin = st.pin.lock().unwrap().clone();
        if n != last_n || pin != last_pin {
            status.set_text(format!("PIN {pin}  -  {}", if n > 0 { "connected" } else { "waiting" }));
            if let Some(t) = &tray {
                let _ = t.set_icon(Some(icon(n > 0)));
                let _ = t.set_tooltip(Some(format!("AirPad - PIN {pin}")));
            }
            last_n = n;
            last_pin = pin;
        }

        while let Ok(ev) = MenuEvent::receiver().try_recv() {
            if ev.id == quit.id() {
                tray.take();
                *cf = ControlFlow::Exit;
            } else if ev.id == pause.id() {
                st.paused.store(pause.is_checked(), Ordering::Relaxed);
            } else if ev.id == newpin.id() {
                let p = new_pin();
                let _ = std::fs::write(pin_path(), &p);
                *st.pin.lock().unwrap() = p;
            } else if ev.id == auto.id() {
                set_autostart(auto.is_checked());
            }
        }
    });
}

fn btn(c: &str) -> Button {
    match c {
        "r" => Button::Right,
        "m" => Button::Middle,
        _ => Button::Left,
    }
}

fn handle(stream: TcpStream, st: Arc<State>) {
    let _ = stream.set_nodelay(true);
    let mut w = stream.try_clone().unwrap();
    let mut lines = BufReader::new(stream).lines();
    let want = format!("HELLO {}", st.pin.lock().unwrap());
    match lines.next() {
        Some(Ok(l)) if l == want => {
            let _ = w.write_all(b"OK\n");
        }
        _ => {
            let _ = w.write_all(b"NO\n");
            return;
        }
    }
    st.clients.fetch_add(1, Ordering::Relaxed);
    let mut e = Enigo::new(&Settings::default()).unwrap();
    // The phone batches several lines per packet; each line is applied immediately.
    for line in lines.flatten() {
        if st.paused.load(Ordering::Relaxed) {
            continue;
        }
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
    st.clients.fetch_sub(1, Ordering::Relaxed);
}
