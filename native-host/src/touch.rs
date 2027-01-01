use std::io;
use std::ptr::null;
use std::thread;
use std::time::{Duration, Instant};

use windows_sys::Win32::Foundation::{ERROR_NOT_READY, GetLastError, HWND, POINT, RECT};
use windows_sys::Win32::Graphics::Gdi::ClientToScreen;
use windows_sys::Win32::UI::Input::Pointer::{
    InitializeTouchInjection, InjectTouchInput, POINTER_FLAG_CANCELED, POINTER_FLAG_DOWN,
    POINTER_FLAG_INCONTACT, POINTER_FLAG_INRANGE, POINTER_FLAG_UP, POINTER_FLAG_UPDATE,
    POINTER_TOUCH_INFO, TOUCH_FEEDBACK_NONE,
};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    FindWindowW, GetClientRect, GetWindowTextW, IsWindow, PT_TOUCH, TOUCH_MASK_CONTACTAREA,
    TOUCH_MASK_ORIENTATION, TOUCH_MASK_PRESSURE,
};

use crate::protocol::{
    ACTION_CANCEL, ACTION_HEARTBEAT, ACTION_UP, Contact, MAX_CONTACTS, TouchFrame,
};

pub const PROBE_WINDOW_TITLE: &str = "Holodori Touch Probe";

#[derive(Clone, Debug)]
pub struct TouchTarget {
    pub left: i32,
    pub top: i32,
    pub width: i32,
    pub height: i32,
    hwnd: isize,
    window_title: Vec<u16>,
    title_buffer: Vec<u16>,
}

impl TouchTarget {
    pub fn from_window_title(title: &str) -> io::Result<Self> {
        let window_title = wide(title);
        // Reserve one extra UTF-16 slot beyond the NUL-terminated target so a
        // longer caption sharing the same prefix reads past `expected.len()`.
        let title_buffer = vec![0_u16; window_title.len() + 1];
        let mut target = Self {
            left: 0,
            top: 0,
            width: 1,
            height: 1,
            hwnd: 0,
            window_title,
            title_buffer,
        };
        target.refresh()?;
        Ok(target)
    }

    fn matches_cached_window(&mut self) -> bool {
        if self.hwnd == 0 {
            return false;
        }
        let hwnd = self.hwnd as HWND;
        if unsafe { IsWindow(hwnd) } == 0 {
            return false;
        }
        let expected = &self.window_title[..self.window_title.len() - 1];
        let length = unsafe {
            GetWindowTextW(
                hwnd,
                self.title_buffer.as_mut_ptr(),
                self.title_buffer.len() as i32,
            )
        };
        length >= 0 && &self.title_buffer[..length as usize] == expected
    }

    fn refresh(&mut self) -> io::Result<()> {
        if !self.matches_cached_window() {
            self.hwnd = unsafe { FindWindowW(null(), self.window_title.as_ptr()) } as isize;
        }
        if self.hwnd == 0 {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                "touch target window was closed",
            ));
        }
        let hwnd = self.hwnd as HWND;
        let mut client = RECT::default();
        if unsafe { GetClientRect(hwnd, &mut client) } == 0 {
            self.hwnd = 0;
            return Err(io::Error::last_os_error());
        }

        let mut origin = POINT { x: 0, y: 0 };
        if unsafe { ClientToScreen(hwnd, &mut origin) } == 0 {
            self.hwnd = 0;
            return Err(io::Error::last_os_error());
        }

        self.left = origin.x;
        self.top = origin.y;
        self.width = (client.right - client.left).max(1);
        self.height = (client.bottom - client.top).max(1);
        Ok(())
    }

    fn map(&self, contact: &Contact) -> POINT {
        let x = contact.x.clamp(0.0, 1.0);
        let y = contact.y.clamp(0.0, 1.0);
        POINT {
            x: self.left + (x * (self.width - 1) as f32).round() as i32,
            y: self.top + (y * (self.height - 1) as f32).round() as i32,
        }
    }
}

#[derive(Clone, Copy, Default)]
struct ActiveContact {
    pointer_id: u8,
    location: POINT,
    pressure: u32,
    radius: i32,
}

pub struct TouchInjector {
    target: TouchTarget,
    active: [ActiveContact; MAX_CONTACTS],
    active_count: usize,
    injection: Vec<POINTER_TOUCH_INFO>,
}

impl TouchInjector {
    pub fn new(target: TouchTarget) -> io::Result<Self> {
        if unsafe { InitializeTouchInjection(MAX_CONTACTS as u32, TOUCH_FEEDBACK_NONE) } == 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(Self {
            target,
            active: [ActiveContact::default(); MAX_CONTACTS],
            active_count: 0,
            injection: Vec::with_capacity(MAX_CONTACTS * 2),
        })
    }

    pub fn has_active_input(&self) -> bool {
        self.active_count > 0
    }

    fn find_active(&self, pointer_id: u8) -> Option<&ActiveContact> {
        self.active[..self.active_count]
            .iter()
            .find(|entry| entry.pointer_id == pointer_id)
    }

    pub fn accept(&mut self, frame: &TouchFrame) -> io::Result<()> {
        if frame.session_start() || frame.action == ACTION_CANCEL || !frame.locked() {
            return self.cancel_all();
        }
        if frame.action == ACTION_HEARTBEAT && frame.contacts.is_empty() {
            // Protocol-v4 APKs before snapshot heartbeats sent an empty
            // keepalive. Preserve compatibility with those sessions.
            self.injection.clear();
            for entry in &self.active[..self.active_count] {
                self.injection.push(to_touch_info(
                    entry.pointer_id,
                    *entry,
                    POINTER_FLAG_UPDATE | POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT,
                ));
            }
            if self.injection.is_empty() {
                return Ok(());
            }
            return inject_retry(&self.injection);
        }

        if self.active_count == 0 {
            self.target.refresh()?;
        }
        let mut proposed = [ActiveContact::default(); MAX_CONTACTS];
        let mut present = [0_u64; 4];
        let count = frame.contacts.len();
        for (index, contact) in frame.contacts.iter().enumerate() {
            proposed[index] = self.contact_state(contact);
            let id = contact.pointer_id;
            present[(id >> 6) as usize] |= 1_u64 << (id & 63);
        }

        if frame.action == ACTION_UP
            && let Some(previous) = self.find_active(frame.action_pointer_id)
            && let Some(next) = proposed[..count]
                .iter()
                .find(|entry| entry.pointer_id == frame.action_pointer_id)
            && (previous.location.x != next.location.x || previous.location.y != next.location.y)
        {
            self.injection.clear();
            for entry in &proposed[..count] {
                if self.find_active(entry.pointer_id).is_some() {
                    self.injection.push(to_touch_info(
                        entry.pointer_id,
                        *entry,
                        POINTER_FLAG_UPDATE | POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT,
                    ));
                }
            }
            inject_retry(&self.injection)?;
            self.active[..count].copy_from_slice(&proposed[..count]);
            self.active_count = count;
        }

        self.injection.clear();
        for entry in &self.active[..self.active_count] {
            let id = entry.pointer_id;
            if present[(id >> 6) as usize] & (1_u64 << (id & 63)) == 0 {
                self.injection
                    .push(to_touch_info(id, *entry, POINTER_FLAG_UP));
            }
        }
        for (index, contact) in frame.contacts.iter().enumerate() {
            let Some(flags) = transition_flags(
                self.find_active(contact.pointer_id).is_some(),
                contact.touching(),
            ) else {
                // A host can restart after the original UP was accepted by the
                // old process. Treat that replay as already satisfied.
                continue;
            };
            self.injection
                .push(to_touch_info(contact.pointer_id, proposed[index], flags));
        }

        if !self.injection.is_empty() {
            inject_retry(&self.injection)?;
        }
        self.active_count = 0;
        for (index, contact) in frame.contacts.iter().enumerate() {
            if contact.touching() {
                self.active[self.active_count] = proposed[index];
                self.active_count += 1;
            }
        }
        Ok(())
    }

    pub fn cancel_all(&mut self) -> io::Result<()> {
        if self.active_count == 0 {
            return Ok(());
        }
        self.injection.clear();
        for entry in &self.active[..self.active_count] {
            self.injection.push(to_touch_info(
                entry.pointer_id,
                *entry,
                POINTER_FLAG_UP | POINTER_FLAG_CANCELED,
            ));
        }
        inject_retry(&self.injection)?;
        self.active_count = 0;
        Ok(())
    }

    fn contact_state(&self, contact: &Contact) -> ActiveContact {
        let location = self.target.map(contact);
        let pressure = (contact.pressure.clamp(0.0, 1.0) * 1023.0).round() as u32 + 1;
        let radius = ((contact.touch_major.clamp(0.0, 1.0)
            * self.target.width.min(self.target.height) as f32
            * 0.5)
            .round() as i32)
            .clamp(2, 32);
        ActiveContact {
            pointer_id: contact.pointer_id,
            location,
            pressure,
            radius,
        }
    }
}

fn transition_flags(was_active: bool, touching: bool) -> Option<u32> {
    match (was_active, touching) {
        (false, true) => Some(POINTER_FLAG_DOWN | POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT),
        (true, true) => Some(POINTER_FLAG_UPDATE | POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT),
        (true, false) => Some(POINTER_FLAG_UP),
        (false, false) => None,
    }
}

impl Drop for TouchInjector {
    fn drop(&mut self) {
        let deadline = Instant::now() + Duration::from_millis(8);
        while self.has_active_input() && Instant::now() < deadline {
            if self.cancel_all().is_ok() {
                break;
            }
            thread::yield_now();
        }
    }
}

fn to_touch_info(pointer_id: u8, state: ActiveContact, flags: u32) -> POINTER_TOUCH_INFO {
    let mut info = POINTER_TOUCH_INFO::default();
    info.pointerInfo.pointerType = PT_TOUCH;
    info.pointerInfo.pointerId = u32::from(pointer_id);
    info.pointerInfo.pointerFlags = flags;
    info.pointerInfo.ptPixelLocation = state.location;
    info.touchMask = TOUCH_MASK_CONTACTAREA | TOUCH_MASK_ORIENTATION | TOUCH_MASK_PRESSURE;
    info.rcContact = RECT {
        left: state.location.x - state.radius,
        top: state.location.y - state.radius,
        right: state.location.x + state.radius,
        bottom: state.location.y + state.radius,
    };
    info.orientation = 90;
    info.pressure = state.pressure;
    info
}

fn inject_retry(contacts: &[POINTER_TOUCH_INFO]) -> io::Result<()> {
    let deadline = Instant::now() + Duration::from_millis(3);
    loop {
        if unsafe { InjectTouchInput(contacts.len() as u32, contacts.as_ptr()) } != 0 {
            return Ok(());
        }
        let error = unsafe { GetLastError() };
        if error != ERROR_NOT_READY || Instant::now() >= deadline {
            return Err(io::Error::from_raw_os_error(error as i32));
        }
        thread::yield_now();
    }
}

fn wide(value: &str) -> Vec<u16> {
    value.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_replayed_move_reestablishes_an_unknown_contact() {
        assert_eq!(
            transition_flags(false, true),
            Some(POINTER_FLAG_DOWN | POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT)
        );
        assert_eq!(
            transition_flags(true, true),
            Some(POINTER_FLAG_UPDATE | POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT)
        );
    }

    #[test]
    fn a_replayed_up_for_an_unknown_contact_is_already_satisfied() {
        assert_eq!(transition_flags(false, false), None);
        assert_eq!(transition_flags(true, false), Some(POINTER_FLAG_UP));
    }
}
