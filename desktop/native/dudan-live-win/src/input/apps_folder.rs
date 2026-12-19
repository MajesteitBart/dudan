//! Resolve installed apps by display name or local identity without opening Start.
use super::{Action, ValidatedLaunch, APP_AMBIGUOUS, APP_NOT_FOUND};
use std::path::{Path, PathBuf};
use windows::core::{Interface, PCWSTR, PWSTR};
use windows::Win32::Storage::EnhancedStorage::PKEY_Link_TargetParsingPath;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_LOCAL_SERVER,
    COINIT_APARTMENTTHREADED,
};
use windows::Win32::UI::Shell::{
    ApplicationActivationManager, BHID_EnumItems, FOLDERID_AppsFolder,
    IApplicationActivationManager, IEnumShellItems, IShellItem, IShellItem2, SHGetKnownFolderItem,
    AO_NONE, KF_FLAG_DEFAULT, SIGDN_NORMALDISPLAY, SIGDN_PARENTRELATIVEPARSING,
};

struct Apartment;

impl Apartment {
    fn enter() -> windows::core::Result<Self> {
        unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok()? };
        Ok(Self)
    }
}

impl Drop for Apartment {
    fn drop(&mut self) {
        unsafe { CoUninitialize() };
    }
}

fn shell_string(value: windows::core::Result<PWSTR>) -> Option<String> {
    unsafe {
        let value = value.ok()?;
        if value.is_null() {
            return None;
        }
        let text = value.to_string().ok();
        CoTaskMemFree(Some(value.0.cast()));
        text
    }
}

struct App {
    name: String,
    aumid: Option<String>,
    executable: Option<String>,
}

fn executable_stem(target: &str) -> Option<String> {
    let path = Path::new(target);
    if !path.is_absolute() || !path.extension()?.eq_ignore_ascii_case("exe") {
        return None;
    }
    path.file_stem()?.to_str().map(String::from)
}

fn installed_apps() -> windows::core::Result<Vec<App>> {
    let folder: IShellItem =
        unsafe { SHGetKnownFolderItem(&FOLDERID_AppsFolder, KF_FLAG_DEFAULT, None)? };
    let items: IEnumShellItems = unsafe { folder.BindToHandler(None, &BHID_EnumItems)? };
    let mut apps = Vec::new();
    loop {
        let mut batch = [const { None }; 32];
        let mut fetched = 0;
        unsafe { items.Next(&mut batch, Some(&mut fetched))? };
        if fetched == 0 {
            return Ok(apps);
        }
        for item in batch.into_iter().flatten() {
            let Some(name) = shell_string(unsafe { item.GetDisplayName(SIGDN_NORMALDISPLAY) })
            else {
                continue;
            };
            let id = shell_string(unsafe { item.GetDisplayName(SIGDN_PARENTRELATIVEPARSING) });
            let aumid = id.as_ref().filter(|s| valid_aumid(s)).cloned();
            // Executables are matching evidence only. Never pass the retrieved path to the shell.
            let executable = if aumid.is_none() {
                item.cast::<IShellItem2>()
                    .ok()
                    .and_then(|item| {
                        shell_string(unsafe { item.GetString(&PKEY_Link_TargetParsingPath) })
                    })
                    .as_deref()
                    .and_then(executable_stem)
                    .or_else(|| id.as_deref().and_then(executable_stem))
            } else {
                None
            };
            apps.push(App {
                name,
                aumid,
                executable,
            });
        }
    }
}

// Only packaged identities of the form PackageName_PublisherId!ApplicationId.
// The shell also exposes desktop paths and other parsing names, which are never executable here.
fn valid_aumid(id: &str) -> bool {
    let Some((family, app)) = id.split_once('!') else {
        return false;
    };
    let Some((package, publisher)) = family.split_once('_') else {
        return false;
    };
    let valid_part = |s: &str| {
        s.split('.').all(|part| {
            part.starts_with(|c: char| c.is_ascii_alphanumeric())
                && part.ends_with(|c: char| c.is_ascii_alphanumeric())
                && part.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
        })
    };
    id.len() <= 128
        && (3..=50).contains(&package.len())
        && valid_part(package)
        && publisher.len() == 13
        && publisher.bytes().all(|c| c.is_ascii_alphanumeric())
        && (1..=64).contains(&app.len())
        && valid_part(app)
}

// Keep token boundaries so a request for "Note" cannot open "Notepad".
fn tokens(text: &str) -> Vec<String> {
    let mut result = Vec::new();
    for word in text
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
    {
        let mut start = 0;
        let mut chars = word.char_indices().peekable();
        let mut previous = None::<char>;
        while let Some((i, c)) = chars.next() {
            if c.is_uppercase()
                && previous.is_some_and(|p| {
                    p.is_lowercase()
                        || (p.is_uppercase()
                            && chars.peek().is_some_and(|(_, next)| next.is_lowercase()))
                })
            {
                result.push(word[start..i].to_lowercase());
                start = i;
            }
            previous = Some(c);
        }
        result.push(word[start..].to_lowercase());
    }
    result
}

fn package_tokens(app: &App) -> Vec<String> {
    let Some(id) = &app.aumid else {
        return Vec::new();
    };
    let package = id.split('_').next().unwrap_or_default();
    tokens(
        package
            .split_once('.')
            .map_or(package, |(_, product)| product),
    )
}

fn normalized(name: &str) -> String {
    name.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

fn resolve<'a>(name: &str, apps: &'a [App]) -> Result<&'a App, &'static str> {
    let wanted = normalized(name);
    let mut exact = apps.iter().filter(|app| normalized(&app.name) == wanted);
    if let Some(app) = exact.next() {
        return if exact.next().is_none() {
            Ok(app)
        } else {
            Err(APP_AMBIGUOUS)
        };
    }
    let parts = tokens(name);
    if parts.is_empty() || name.contains('+') {
        return Err(APP_NOT_FOUND);
    }
    let mut matches = apps.iter().filter(|app| {
        let package = package_tokens(app);
        // Keep only whole product suffixes, never a publisher or a partial name.
        package.ends_with(&parts)
            || package.concat() == wanted
            || app
                .executable
                .as_ref()
                .is_some_and(|exe| exe.to_lowercase() == wanted || tokens(exe) == parts)
    });
    let app = matches.next().ok_or(APP_NOT_FOUND)?;
    if matches.next().is_some() {
        return Err(APP_AMBIGUOUS);
    }
    Ok(app)
}

fn candidates(name: &str, apps: &[App]) -> Vec<String> {
    let mut wanted = tokens(name);
    wanted.sort();
    wanted.dedup();
    let mut ranked = Vec::new();
    for app in apps {
        if !super::safe_app_name(&app.name) {
            continue;
        }
        let mut words = tokens(&app.name);
        let display = wanted.iter().filter(|w| words.contains(w)).count();
        words.extend(package_tokens(app));
        if let Some(exe) = &app.executable {
            words.extend(tokens(exe));
        }
        let overlap = wanted.iter().filter(|w| words.contains(w)).count();
        if overlap > 0 {
            ranked.push((
                std::cmp::Reverse((overlap, display)),
                normalized(&app.name),
                &app.name,
            ));
        }
    }
    ranked.sort();
    let mut names = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for (_, key, label) in ranked {
        if seen.insert(key) {
            names.push(label.clone());
        }
        if names.len() == 15 {
            break;
        }
    }
    names
}

fn not_found(name: &str, apps: &[App]) -> serde_json::Value {
    serde_json::json!({"launched": false, "kind": "not_found", "target": name, "candidates": candidates(name, apps)})
}

// Never let an identity match override ambiguous Start menu shortcuts.
pub(super) fn suggestions(name: &str) -> Result<serde_json::Value, String> {
    let _apartment = Apartment::enter().map_err(|_| APP_AMBIGUOUS)?;
    let apps = installed_apps().map_err(|_| APP_AMBIGUOUS)?;
    Ok(not_found(name, &apps))
}

pub(super) fn launch(
    name: &str,
    roots: &[PathBuf],
    guard: &Action<'_>,
    progress: &super::WindowCall,
) -> Result<serde_json::Value, String> {
    let _apartment = Apartment::enter().map_err(|_| APP_NOT_FOUND)?;
    let apps = installed_apps().map_err(|_| APP_NOT_FOUND)?;
    let Ok(app) = resolve(name, &apps) else {
        return Ok(not_found(name, &apps));
    };
    let Some(id) = &app.aumid else {
        // An executable-name match can select an installed shortcut, never an arbitrary path.
        let Ok(shell_target) = super::resolve_app(&app.name.to_lowercase(), roots) else {
            return Ok(not_found(name, &apps));
        };
        return super::launch_shell_target(
            ValidatedLaunch {
                normalized_target: name.to_lowercase(),
                shell_target,
                kind: "app",
            },
            guard,
            progress,
        );
    };
    let wide: Vec<u16> = id.encode_utf16().chain([0]).collect();
    let manager: IApplicationActivationManager =
        unsafe { CoCreateInstance(&ApplicationActivationManager, None, CLSCTX_LOCAL_SERVER) }
            .map_err(|_| "app activation unavailable")?;
    guard.check_start()?;
    guard.commit(|| unsafe {
        progress.enter()?;
        manager
            .ActivateApplication(PCWSTR(wide.as_ptr()), PCWSTR::null(), AO_NONE)
            .map_err(|_| "app activation failed".to_string())
    })?;
    Ok(serde_json::json!({"launched": true, "target": name, "resolved": id, "kind": "app"}))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packaged(label: &str, id: &str) -> App {
        assert!(valid_aumid(id));
        App {
            name: label.into(),
            aumid: Some(id.into()),
            executable: None,
        }
    }

    #[test]
    fn resolves_only_unique_installed_display_names() {
        let notes = "Example.PlainNote_abcd1234efghi!App";
        let calc = "Example.PocketCalc_123456789abcd!Calculator.Main";
        let mut apps = vec![
            packaged("Plain Note", notes),
            packaged("Pocket Calculator", calc),
        ];
        assert_eq!(
            resolve("PLAIN  note", &apps).unwrap().aumid.as_deref(),
            Some(notes)
        );
        assert_eq!(
            resolve("pocket calculator", &apps)
                .unwrap()
                .aumid
                .as_deref(),
            Some(calc)
        );
        assert_eq!(resolve("calculator", &apps).err(), Some(APP_NOT_FOUND));
        assert_eq!(resolve(notes, &apps).err(), Some(APP_NOT_FOUND));
        apps.push(packaged("Plain Note", "Another.Note_abcdefghijklm!App"));
        assert_eq!(
            resolve("plain note", &apps).err(),
            Some("ambiguous app name")
        );
    }

    #[test]
    fn localized_names_match_only_unique_package_tokens() {
        let mut apps = vec![
            packaged("Kladblok", "Example.WindowsNotepad_abcdefghijklm!App"),
            packaged(
                "Rekenmachine",
                "Example.WindowsCalculator_abcdefghijklm!App",
            ),
        ];
        for name in ["Notepad", "Windows Notepad", "windowsnotepad"] {
            assert_eq!(resolve(name, &apps).unwrap().name, "Kladblok");
        }
        assert_eq!(resolve("Calculator", &apps).unwrap().name, "Rekenmachine");
        for name in ["Example", "Note", "Windows", "App", "abcdefghijklm"] {
            assert_eq!(resolve(name, &apps).err(), Some(APP_NOT_FOUND));
        }
        apps.push(packaged(
            "Notities",
            "Other.Studio.Notepad_123456789abcd!App",
        ));
        assert_eq!(resolve("Notepad", &apps).err(), Some("ambiguous app name"));
        assert_eq!(resolve("Kladblok", &apps).unwrap().name, "Kladblok");
        assert_eq!(candidates("Notepad", &apps), ["Kladblok", "Notities"]);
    }

    #[test]
    fn desktop_identity_uses_only_the_executable_stem() {
        let mut apps = vec![App {
            name: "Tekenen".into(),
            aumid: None,
            executable: executable_stem(r"C:\PrivateFolder\SketchPad.EXE"),
        }];
        for name in ["SketchPad", "sketch pad"] {
            assert_eq!(resolve(name, &apps).unwrap().name, "Tekenen");
        }
        assert!(resolve("PrivateFolder", &apps).is_err());
        assert!(resolve("Sketch", &apps).is_err());
        assert_eq!(candidates("Sketch editor", &apps), ["Tekenen"]);
        assert!(executable_stem(r"C:\path\tool.exe --flag").is_none());
        apps.push(App {
            name: "Schilderen".into(),
            aumid: None,
            executable: Some("SketchPad".into()),
        });
        assert_eq!(
            resolve("SketchPad", &apps).err(),
            Some("ambiguous app name")
        );
    }

    #[test]
    fn suggestions_are_bounded_ordered_display_names_only() {
        let mut apps: Vec<_> = (0..20)
            .rev()
            .map(|n| packaged(&format!("Note {n:02}"), "Example.Tool_abcdefghijklm!App"))
            .collect();
        apps.push(packaged("Note Editor", "Example.Editor_abcdefghijklm!App"));
        apps.push(packaged(
            "Schrijven",
            "Example.NoteEditor_abcdefghijklm!App",
        ));
        apps.push(packaged("Note 00", "Example.Tool_abcdefghijklm!App"));
        apps.push(packaged(
            r"C:\Note\Editor",
            "Example.Tool_abcdefghijklm!App",
        ));
        apps.push(packaged(
            "Note.Editor_abcdefghijklm!App",
            "Example.Tool_abcdefghijklm!App",
        ));
        let names = candidates("Note Editor Pro", &apps);
        assert_eq!(names.len(), 15);
        assert_eq!(&names[..3], ["Note Editor", "Schrijven", "Note 00"]);
        assert_eq!(names.last().unwrap(), "Note 12");
        apps.reverse();
        assert_eq!(names, candidates("Note Editor Pro", &apps));
        assert!(candidates("Unrelated", &apps).is_empty());
        let reply = not_found("Note Editor Pro", &apps);
        assert_eq!(reply["kind"], "not_found");
        assert_eq!(reply["candidates"], serde_json::json!(names));
        assert!(!reply.to_string().contains("abcdefghijklm"));
    }

    #[test]
    fn exact_display_name_precedes_identity_and_conflicting_identities_are_ambiguous() {
        let mut apps = vec![
            packaged("Tekst", "Example.WindowsNotepad_abcdefghijklm!App"),
            App {
                name: "Writer".into(),
                aumid: None,
                executable: Some("Notepad".into()),
            },
        ];
        assert_eq!(resolve("Notepad", &apps).err(), Some("ambiguous app name"));
        apps.push(packaged("Notepad", "Other.Editor_abcdefghijklm!App"));
        assert_eq!(resolve("Notepad", &apps).unwrap().name, "Notepad");
    }

    #[test]
    fn rejects_non_packaged_targets_and_arguments_from_shell_items() {
        for id in [
            "",
            "shell:AppsFolder",
            "file:///example",
            r"C:\Tools\Example.exe",
            "Example.App_abcdefghijklm!Main --flag",
            "Example.App_abcdefghijklm!Main&calc",
            "Example.App_abcdefghijklm!Main\0hidden",
            "Example.App_abcdefghijklm!Main!Other",
            "Example.App_short!Main",
            "Example.App_abcdefghijklm!",
            "Example..App_abcdefghijklm!Main",
            "Example.App_abcdefghijklm!../Main",
            "Example.App_abcdefghijklm!Main:arg",
        ] {
            assert!(!valid_aumid(id), "{id:?}");
        }
    }
}
