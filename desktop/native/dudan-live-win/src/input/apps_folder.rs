//! Resolve a packaged app by its installed display name without opening Start.
use super::{Action, APP_NOT_FOUND};
use windows::core::PCWSTR;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_LOCAL_SERVER,
    COINIT_APARTMENTTHREADED,
};
use windows::Win32::UI::Shell::{
    ApplicationActivationManager, BHID_EnumItems, FOLDERID_AppsFolder,
    IApplicationActivationManager, IEnumShellItems, IShellItem, SHGetKnownFolderItem, AO_NONE,
    KF_FLAG_DEFAULT, SIGDN, SIGDN_NORMALDISPLAY, SIGDN_PARENTRELATIVEPARSING,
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

fn shell_name(item: &IShellItem, kind: SIGDN) -> Option<String> {
    unsafe {
        let value = item.GetDisplayName(kind).ok()?;
        let text = value.to_string().ok();
        CoTaskMemFree(Some(value.0.cast()));
        text
    }
}

fn installed_apps() -> windows::core::Result<Vec<(String, IShellItem)>> {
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
            if let Some(name) = shell_name(&item, SIGDN_NORMALDISPLAY) {
                apps.push((name, item));
            }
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

fn resolve<T>(
    name: &str,
    apps: &[(String, T)],
    read_id: impl FnOnce(&T) -> Option<String>,
) -> Result<String, String> {
    let normalize = |s: &str| {
        s.split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
            .to_lowercase()
    };
    let wanted = normalize(name);
    let mut matches = apps.iter().filter(|(label, _)| normalize(label) == wanted);
    let (_, item) = matches.next().ok_or(APP_NOT_FOUND)?;
    if matches.next().is_some() {
        return Err("ambiguous app name".into());
    }
    // Read only the unique match's identity. A duplicate with no usable ID is still ambiguous.
    read_id(item)
        .filter(|id| valid_aumid(id))
        .ok_or_else(|| "unsupported or unsafe launch target".into())
}

fn resolve_installed(name: &str) -> Result<String, String> {
    let apps = installed_apps().map_err(|_| APP_NOT_FOUND)?;
    resolve(name, &apps, |item| {
        shell_name(item, SIGDN_PARENTRELATIVEPARSING)
    })
}

pub(super) fn launch(name: &str, guard: &Action<'_>) -> Result<serde_json::Value, String> {
    let _apartment = Apartment::enter().map_err(|_| APP_NOT_FOUND)?;
    let id = resolve_installed(name)?;
    let wide: Vec<u16> = id.encode_utf16().chain([0]).collect();
    let manager: IApplicationActivationManager =
        unsafe { CoCreateInstance(&ApplicationActivationManager, None, CLSCTX_LOCAL_SERVER) }
            .map_err(|_| "app activation unavailable")?;
    guard.check_start()?;
    guard.commit(|| unsafe {
        manager
            .ActivateApplication(PCWSTR(wide.as_ptr()), PCWSTR::null(), AO_NONE)
            .map_err(|_| "app activation failed".to_string())
    })?;
    Ok(serde_json::json!({"launched": true, "target": name, "resolved": id, "kind": "app"}))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn resolve_fake(name: &str, apps: &[(String, String)]) -> Result<String, String> {
        resolve(name, apps, |id| Some(id.clone()))
    }

    #[test]
    fn resolves_only_unique_installed_display_names() {
        let notes = "Example.PlainNote_abcd1234efghi!App";
        let calc = "Example.PocketCalc_123456789abcd!Calculator.Main";
        let mut apps = vec![
            ("Plain Note".into(), notes.into()),
            ("Pocket Calculator".into(), calc.into()),
        ];
        assert_eq!(resolve_fake("PLAIN  note", &apps).unwrap(), notes);
        assert_eq!(resolve_fake("pocket calculator", &apps).unwrap(), calc);
        assert_eq!(
            resolve_fake("calculator", &apps).unwrap_err(),
            APP_NOT_FOUND
        );
        assert_eq!(resolve_fake(notes, &apps).unwrap_err(), APP_NOT_FOUND);
        apps.push(("Plain Note".into(), "Another.Note_abcdefghijklm!App".into()));
        assert_eq!(
            resolve("plain note", &apps, |_| panic!(
                "ambiguous lookup read an ID"
            ))
            .unwrap_err(),
            "ambiguous app name"
        );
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
            let apps = vec![("Example".into(), id.into())];
            assert!(resolve_fake("Example", &apps).is_err(), "{id:?}");
        }
    }
}
