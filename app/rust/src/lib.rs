// SPDX-License-Identifier: Apache-2.0
//
// JNI bridge for NyxRoot Manager. Keeps all socket/protocol logic in Rust
// and exposes four tiny functions to the Java Activity.
use std::io::{self, Read, Write};
#[cfg(target_os = "android")]
use std::os::android::net::SocketAddrExt;
#[cfg(not(target_os = "android"))]
use std::os::linux::net::SocketAddrExt;
use std::os::unix::net::{SocketAddr, UnixStream};

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring};
use jni::JNIEnv;

const SOCKET_NAME: &[u8] = b"nyxroot";
const MAX_RESPONSE: u32 = 64 * 1024 * 1024;
const MAX_POLICY: u32 = 1024 * 1024;

fn connect() -> io::Result<UnixStream> {
    let addr = SocketAddr::from_abstract_name(SOCKET_NAME)?;
    UnixStream::connect_addr(&addr)
}

fn read_u32(s: &mut UnixStream) -> io::Result<u32> {
    let mut b = [0u8; 4];
    s.read_exact(&mut b)?;
    Ok(u32::from_le_bytes(b))
}

fn write_u32(s: &mut UnixStream, v: u32) -> io::Result<()> {
    s.write_all(&v.to_le_bytes())
}

fn read_blob(s: &mut UnixStream, len: u32, max: u32) -> io::Result<Vec<u8>> {
    if len > max {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "oversized response"));
    }
    let mut buf = vec![0u8; len as usize];
    if len > 0 {
        s.read_exact(&mut buf)?;
    }
    Ok(buf)
}

fn exec(cmd: &str) -> io::Result<String> {
    let mut s = connect()?;
    s.write_all(b"C")?;
    write_u32(&mut s, cmd.len() as u32)?;
    s.write_all(cmd.as_bytes())?;
    let status = read_u32(&mut s)?;
    let len = read_u32(&mut s)?;
    let buf = read_blob(&mut s, len, MAX_RESPONSE)?;
    Ok(format!("{}\n{}", status, String::from_utf8_lossy(&buf)))
}

fn allowed() -> io::Result<String> {
    let mut s = connect()?;
    s.write_all(b"L")?;
    let status = read_u32(&mut s)?;
    let len = read_u32(&mut s)?;
    if status != 0 {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "not authorized"));
    }
    let buf = read_blob(&mut s, len, MAX_POLICY)?;
    Ok(format!("OK\n{}", String::from_utf8_lossy(&buf)))
}

fn toggle(uid: u32, pkg: &str, allow: bool) -> io::Result<bool> {
    let mut s = connect()?;
    s.write_all(b"T")?;
    write_u32(&mut s, uid)?;
    s.write_all(&[if allow { 1 } else { 0 }])?;
    write_u32(&mut s, pkg.len() as u32)?;
    s.write_all(pkg.as_bytes())?;
    let rc = read_u32(&mut s)?;
    Ok(rc == 0)
}

fn new_jstring(env: &mut JNIEnv, value: String) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_dev_nyxroot_manager_RootBridge_nativeExec(
    mut env: JNIEnv,
    _class: JClass,
    cmd: JString,
) -> jstring {
    let command: String = match env.get_string(&cmd) {
        Ok(s) => s.into(),
        Err(_) => return new_jstring(&mut env, "255\ninvalid command string".to_string()),
    };
    let result = exec(&command).unwrap_or_else(|e| format!("255\nrootd unavailable: {}", e));
    new_jstring(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_dev_nyxroot_manager_RootBridge_nativeAllowed(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let result = allowed().unwrap_or_else(|e| format!("ERR\n{}", e));
    new_jstring(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_dev_nyxroot_manager_RootBridge_nativeToggle(
    mut env: JNIEnv,
    _class: JClass,
    uid: jint,
    pkg: JString,
    allow: jboolean,
) -> jboolean {
    let package: String = match env.get_string(&pkg) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };
    match toggle(uid as u32, &package, allow != 0) {
        Ok(true) => 1,
        _ => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_nyxroot_manager_RootBridge_nativePing(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if connect().is_ok() { 1 } else { 0 }
}
