// CallMeow for Windows: a small native window around the chat UI in ../../server/webapp (0.9.0:
// the same files the server serves as the web app at /app/).
// 0.8.3: closing or minimizing the window keeps CallMeow running in the tray (messages and
// notifications keep coming); right-click the tray icon and choose Exit to quit.
// No console window in release builds.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::sync::atomic::{AtomicBool, Ordering};
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, WindowEvent};
use tauri_plugin_notification::NotificationExt;

static TOLD_TRAY: AtomicBool = AtomicBool::new(false);

fn show_main(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
    }
}

/// The first time the window goes to the tray, say so once, so it doesn't look like it quit.
fn tell_tray(app: &AppHandle) {
    if !TOLD_TRAY.swap(true, Ordering::SeqCst) {
        let _ = app
            .notification()
            .builder()
            .title("CallMeow")
            .body("CallMeow در Tray باز است. برای بستن کامل: راست‌کلیک روی آیکون و خروج.")
            .show();
    }
}

fn main() {
    tauri::Builder::default()
        // a second launch just brings the open window to the front
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| show_main(app)))
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_opener::init())
        .setup(|app| {
            let open = MenuItem::with_id(app, "open", "باز کردن CallMeow", true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "خروج (Exit)", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&open, &quit])?;
            let mut tray = TrayIconBuilder::with_id("main")
                .tooltip("CallMeow")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, e| match e.id.as_ref() {
                    "open" => show_main(app),
                    "quit" => app.exit(0),
                    _ => {}
                })
                .on_tray_icon_event(|tray, e| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = e
                    {
                        show_main(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray = tray.icon(icon.clone());
            }
            tray.build(app)?;
            Ok(())
        })
        .on_window_event(|w, e| match e {
            // the close button (X) hides to the tray instead of quitting
            WindowEvent::CloseRequested { api, .. } => {
                api.prevent_close();
                let _ = w.hide();
                tell_tray(w.app_handle());
            }
            // minimizing also goes to the tray, off the taskbar
            WindowEvent::Resized(_) => {
                if w.is_minimized().unwrap_or(false) {
                    let _ = w.hide();
                    tell_tray(w.app_handle());
                }
            }
            _ => {}
        })
        .run(tauri::generate_context!())
        .expect("error while running CallMeow");
}
