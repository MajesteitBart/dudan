//! Excel's native object model is scoped to the focused worksheet window.
//! Only fixed members are dispatched. User input is always data.
use std::mem::{size_of, ManuallyDrop};

use serde_json::Value;
use windows::core::{Interface, GUID, PCWSTR};
use windows::Win32::Foundation::{DISP_E_PARAMNOTFOUND, HWND};
use windows::Win32::System::Com::{
    CoInitializeEx, CoUninitialize, IDispatch, COINIT_APARTMENTTHREADED, DISPATCH_FLAGS,
    DISPATCH_METHOD, DISPATCH_PROPERTYGET, DISPATCH_PROPERTYPUT, DISPPARAMS, SAFEARRAYBOUND,
};
use windows::Win32::System::Ole::{SafeArrayCreate, SafeArrayPutElement, DISPID_PROPERTYPUT};
use windows::Win32::System::Variant::{
    VARIANT, VARIANT_0, VARIANT_0_0, VARIANT_0_0_0, VT_ARRAY, VT_BOOL, VT_ERROR, VT_VARIANT,
};
use windows::Win32::UI::Accessibility::AccessibleObjectFromWindow;
use windows::Win32::UI::WindowsAndMessaging::{
    GetAncestor, GetClassNameW, GetForegroundWindow, GetGUIThreadInfo, GetWindowThreadProcessId,
    GA_ROOT, GUITHREADINFO, OBJID_NATIVEOM,
};

use crate::input::{process_name_for_hwnd, Action};

fn class_is(hwnd: HWND, expected: &str) -> bool {
    let mut name = [0u16; 64];
    let len = unsafe { GetClassNameW(hwnd, &mut name) } as usize;
    name[..len].iter().copied().eq(expected.encode_utf16())
}

/// Reject edit mode (EXCEL6), the ribbon, dialogs and background workbooks.
pub(crate) fn focused_grid(foreground: u64) -> Option<HWND> {
    let main = unsafe { GetForegroundWindow() };
    if foreground == 0
        || main.0 as usize as u64 != foreground
        || !class_is(main, "XLMAIN")
        || !process_name_for_hwnd(main).eq_ignore_ascii_case("EXCEL.EXE")
    {
        return None;
    }
    let thread = unsafe { GetWindowThreadProcessId(main, None) };
    let mut gui = GUITHREADINFO {
        cbSize: size_of::<GUITHREADINFO>() as u32,
        ..Default::default()
    };
    unsafe { GetGUIThreadInfo(thread, &mut gui) }.ok()?;
    let grid = gui.hwndFocus;
    (thread != 0
        && gui.hwndActive == main
        && unsafe { GetWindowThreadProcessId(grid, None) } == thread
        && unsafe { GetAncestor(grid, GA_ROOT) } == main
        && class_is(grid, "EXCEL7"))
    .then_some(grid)
}

fn valid_text(value: &str, limit: usize) -> bool {
    !value.trim().is_empty()
        && !value.trim_start().starts_with(['=', '+', '-', '@'])
        && value.encode_utf16().count() <= limit
        && !value.chars().any(char::is_control)
}

fn validate(headers: &[String], rows: &[Vec<Value>], title: Option<&str>) -> Result<(), String> {
    let mut seen = std::collections::HashSet::new();
    if !(2..=12).contains(&headers.len())
        || !(1..=100).contains(&rows.len())
        || headers
            .iter()
            .any(|h| !valid_text(h, 64) || !seen.insert(h.trim().to_lowercase()))
        || title.is_some_and(|t| headers.len() != 2 || !valid_text(t, 120))
    {
        return Err("excel_invalid_table".into());
    }
    for row in rows {
        if row.len() != headers.len()
            || row.iter().any(|v| match v {
                Value::String(s) => !valid_text(s, 256),
                Value::Number(n) => !n.as_f64().is_some_and(f64::is_finite),
                _ => true,
            })
            || (title.is_some() && (!row[0].is_string() || !row[1].is_number()))
        {
            return Err("excel_invalid_row".into());
        }
    }
    Ok(())
}

// Windows' VARIANT owns its payload and calls VariantClear on drop, including
// the SAFEARRAY and the BSTRs copied into it. Always wrap immediately.
fn omitted() -> VARIANT {
    VARIANT {
        Anonymous: VARIANT_0 {
            Anonymous: ManuallyDrop::new(VARIANT_0_0 {
                vt: VT_ERROR,
                Anonymous: VARIANT_0_0_0 {
                    scode: DISP_E_PARAMNOTFOUND.0,
                },
                ..Default::default()
            }),
        },
    }
}

fn table_values(headers: &[String], rows: &[Vec<Value>]) -> Result<VARIANT, String> {
    let bound = |size| SAFEARRAYBOUND {
        cElements: size as u32,
        lLbound: 1,
    };
    let bounds = [bound(rows.len() + 1), bound(headers.len())];
    let array = unsafe { SafeArrayCreate(VT_VARIANT, 2, bounds.as_ptr()) };
    if array.is_null() {
        return Err("excel_array_failed".into());
    }
    let values = VARIANT {
        Anonymous: VARIANT_0 {
            Anonymous: ManuallyDrop::new(VARIANT_0_0 {
                vt: VT_ARRAY | VT_VARIANT,
                Anonymous: VARIANT_0_0_0 { parray: array },
                ..Default::default()
            }),
        },
    };
    let put = |r: usize, c: usize, value: VARIANT| {
        let indices = [r as i32 + 1, c as i32 + 1];
        unsafe { SafeArrayPutElement(array, indices.as_ptr(), std::ptr::from_ref(&value).cast()) }
            .map_err(|_| "excel_array_failed")
    };
    // Excel consumes the literal prefix on Value2 assignment. Keep "001" and
    // "1/2" as text regardless of locale, while sending JSON numbers as VT_R8.
    let literal = |s: &str| VARIANT::from(format!("'{s}").as_str());
    for (col, header) in headers.iter().enumerate() {
        put(0, col, literal(header))?;
    }
    for (r, row) in rows.iter().enumerate() {
        for (c, cell) in row.iter().enumerate() {
            let value = match cell {
                Value::String(s) => literal(s),
                _ => VARIANT::from(cell.as_f64().ok_or("excel_invalid_row")?),
            };
            put(r + 1, c, value)?;
        }
    }
    Ok(values)
}

struct Apartment;
impl Drop for Apartment {
    fn drop(&mut self) {
        unsafe { CoUninitialize() };
    }
}

struct Target<'a> {
    action: &'a Action<'a>,
    foreground: u64,
    grid: HWND,
}

struct Object<'a>(&'a Target<'a>, IDispatch);

impl<'a> Object<'a> {
    fn invoke(
        &self,
        name: &'static str,
        flags: DISPATCH_FLAGS,
        args: &mut [VARIANT],
    ) -> Result<VARIANT, String> {
        const ENGLISH: u32 = 0x0409;
        let wide: Vec<u16> = name.encode_utf16().chain([0]).collect();
        let iid = GUID::zeroed();
        let mut id = 0;
        unsafe {
            self.1
                .GetIDsOfNames(&iid, &PCWSTR(wide.as_ptr()), 1, ENGLISH, &mut id)
        }
        .map_err(|_| format!("excel_unavailable_{name}"))?;
        // Automation passes positional arguments last to first. Property
        // assignment also needs the named argument DISPID_PROPERTYPUT.
        args.reverse();
        let mut params = DISPPARAMS::default();
        if !args.is_empty() {
            params.rgvarg = args.as_mut_ptr();
            params.cArgs = args.len() as u32;
        }
        let mut put_id = DISPID_PROPERTYPUT;
        if flags == DISPATCH_PROPERTYPUT {
            params.rgdispidNamedArgs = &mut put_id;
            params.cNamedArgs = 1;
        }
        let call = || {
            let mut out = VARIANT::default();
            unsafe {
                self.1.Invoke(
                    id,
                    &iid,
                    ENGLISH,
                    flags,
                    &params,
                    Some(&mut out),
                    None,
                    None,
                )
            }
            .map_err(|_| format!("excel_failed_{name}"))?;
            Ok(out)
        };
        if flags == DISPATCH_PROPERTYGET {
            return call();
        }
        self.0.action.commit(|| {
            if focused_grid(self.0.foreground) != Some(self.0.grid) {
                return Err("excel_focus_changed".into());
            }
            call()
        })
    }

    fn get(&self, name: &'static str) -> Result<VARIANT, String> {
        self.invoke(name, DISPATCH_PROPERTYGET, &mut [])
    }

    fn number(&self, name: &'static str) -> Result<f64, String> {
        f64::try_from(&self.get(name)?).map_err(|_| format!("excel_invalid_{name}"))
    }

    fn is_false(&self, name: &'static str) -> Result<bool, String> {
        let v = self.get(name)?;
        Ok(v.vt() == VT_BOOL && bool::try_from(&v) == Ok(false))
    }

    fn object(&self, name: &'static str, args: &mut [VARIANT]) -> Result<Self, String> {
        self.dispatch(name, DISPATCH_PROPERTYGET, args)
    }

    fn dispatch(
        &self,
        name: &'static str,
        flags: DISPATCH_FLAGS,
        args: &mut [VARIANT],
    ) -> Result<Self, String> {
        let v = self.invoke(name, flags, args)?;
        let dispatch = IDispatch::try_from(&v).map_err(|_| format!("excel_missing_{name}"))?;
        Ok(Self(self.0, dispatch))
    }

    fn put(&self, name: &'static str, value: VARIANT) -> Result<(), String> {
        self.invoke(name, DISPATCH_PROPERTYPUT, &mut [value])
            .map(drop)
    }

    fn reference(&self) -> VARIANT {
        self.1.clone().into()
    }
}

fn with_sheet(
    action: &Action<'_>,
    foreground: u64,
    needs_chart: bool,
    edit: impl FnOnce(Object<'_>, Object<'_>, Object<'_>) -> Result<(), String>,
) -> Result<(), String> {
    action.check_start()?;
    action.ticket.validate_foreground(foreground)?;
    let grid = focused_grid(foreground).ok_or("excel_grid_required")?;
    let target = Target {
        action,
        foreground,
        grid,
    };
    unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED) }
        .ok()
        .map_err(|_| "excel_com_failed")?;
    let _apartment = Apartment;
    let mut raw = std::ptr::null_mut();
    unsafe { AccessibleObjectFromWindow(grid, OBJID_NATIVEOM.0 as u32, &IDispatch::IID, &mut raw) }
        .map_err(|_| "excel_window_unavailable")?;
    if raw.is_null() {
        return Err("excel_window_unavailable".into());
    }
    let window = Object(&target, unsafe { IDispatch::from_raw(raw) });
    let cell = window.object("ActiveCell", &mut [])?;
    let sheet = cell.object("Worksheet", &mut [])?;
    const XL_WORKSHEET: f64 = -4167.0;
    if sheet.number("Type")? != XL_WORKSHEET
        || window.object("SelectedSheets", &mut [])?.number("Count")? != 1.0
        || !sheet.object("Parent", &mut [])?.is_false("ReadOnly")?
        || !sheet.is_false("ProtectContents")?
        || (needs_chart && !sheet.is_false("ProtectDrawingObjects")?)
    {
        return Err("excel_editable_sheet_required".into());
    }
    edit(window, cell, sheet)
}

pub fn insert_table(
    action: &Action<'_>,
    foreground: u64,
    headers: &[String],
    rows: &[Vec<Value>],
    bar_title: Option<&str>,
) -> Result<(), String> {
    validate(headers, rows, bar_title)?;
    with_sheet(
        action,
        foreground,
        bar_title.is_some(),
        |window, cell, sheet| {
            // Resize fails at the actual worksheet boundary, including older workbooks.
            let height = rows.len() as i32 + 1;
            let width = headers.len() as i32;
            let area = cell.object("Resize", &mut [height.into(), width.into()])?;
            let columns = area.object("EntireColumn", &mut [])?;
            if !columns.is_false("Hidden")?
                || !area.object("EntireRow", &mut [])?.is_false("Hidden")?
            {
                return Err("excel_visible_cells_required".into());
            }
            let functions = window
                .object("Application", &mut [])?
                .object("WorksheetFunction", &mut [])?;
            let lists = sheet.object("ListObjects", &mut [])?;
            let shapes = sheet.object("Shapes", &mut [])?;
            let write_table = || {
                let values = table_values(headers, rows)?;
                check_space(&area, &functions, &lists, &shapes, true)?;
                // Column widths affect the whole sheet. Leave widths alone for columns
                // that already contain data outside the new table.
                let empty_columns =
                    functions.invoke("CountA", DISPATCH_METHOD, &mut [columns.reference()])?;
                let fit = f64::try_from(&empty_columns) == Ok(0.0);
                // Empty cells can still have date, text or custom display formats.
                area.put("NumberFormat", "General".into())?;
                area.put("Value2", values)?;
                // xlSrcRange, Source, omitted LinkSource, xlYes (use the first row as headers).
                lists.dispatch(
                    "Add",
                    DISPATCH_METHOD,
                    &mut [1.into(), area.reference(), omitted(), 1.into()],
                )?;
                if fit {
                    columns.invoke("AutoFit", DISPATCH_METHOD, &mut [])?;
                }
                Ok(())
            };
            if let Some(title) = bar_title {
                let (w, h) = write_with_chart_space(
                    || chart_space(&cell, height, &functions, &lists, &shapes),
                    write_table,
                )?;
                bar_chart(&sheet, &area, title, w, h)?;
            } else {
                write_table()?;
            }
            Ok(())
        },
    )
}

/// Reject occupied space before editing. Both ListObjects.Add and AutoFit can then
/// move the chart slot over a fixed shape, so only use the final measurement.
fn write_with_chart_space(
    mut measure: impl FnMut() -> Result<(f64, f64), String>,
    write: impl FnOnce() -> Result<(), String>,
) -> Result<(f64, f64), String> {
    measure()?;
    write()?;
    measure().map_err(|_| "excel_table_inserted_no_chart".into())
}

/// A later utterance may ask for a chart. Resolve it from Excel's current
/// selection, without recreating the table or trusting an old cell address.
pub fn chart_selected_table(
    action: &Action<'_>,
    foreground: u64,
    title: Option<&str>,
) -> Result<(), String> {
    const SELECT: &str = "excel_select_table";
    with_sheet(action, foreground, true, |window, cell, sheet| {
        let table = cell.object("ListObject", &mut []).map_err(|_| SELECT)?;
        let area = table.object("Range", &mut [])?;
        let columns = table.object("ListColumns", &mut [])?;
        let height = area.object("Rows", &mut [])?.number("Count")? as i32;
        if columns.number("Count")? != 2.0
            || !(2..=101).contains(&height)
            || !table.is_false("ShowTotals")?
            || table.is_false("ShowHeaders")?
            || !area.object("EntireColumn", &mut [])?.is_false("Hidden")?
            || !area.object("EntireRow", &mut [])?.is_false("Hidden")?
        {
            return Err(SELECT.into());
        }
        let functions = window
            .object("Application", &mut [])?
            .object("WorksheetFunction", &mut [])?;
        let column = |i: i32| {
            columns.dispatch(
                "Item",
                DISPATCH_PROPERTYGET | DISPATCH_METHOD,
                &mut [i.into()],
            )
        };
        let values = column(2)?;
        let data = values.object("DataBodyRange", &mut [])?;
        let categories = column(1)?.object("DataBodyRange", &mut [])?;
        let count = |method, range: &Object| {
            let v = functions.invoke(method, DISPATCH_METHOD, &mut [range.reference()])?;
            f64::try_from(&v).map_err(|_| SELECT.to_string())
        };
        let rows = f64::from(height - 1);
        if count("Count", &data)? != rows
            || count("CountA", &categories)? != rows
            || count("Count", &categories)? != 0.0
        {
            return Err(SELECT.into());
        }
        let name = match title {
            Some(t) => t.to_owned(),
            None => {
                let v = values.get("Name")?;
                if v.vt() != windows::Win32::System::Variant::VT_BSTR {
                    return Err(SELECT.into());
                }
                // VT_BSTR selects this member and the VARIANT owns it until the copy completes.
                unsafe { v.Anonymous.Anonymous.Anonymous.bstrVal.to_string() }
            }
        };
        if !valid_text(&name, 120) {
            return Err(SELECT.into());
        }
        let corner = area.object("Item", &mut [1.into(), 1.into()])?;
        let lists = sheet.object("ListObjects", &mut [])?;
        let shapes = sheet.object("Shapes", &mut [])?;
        let (width, height) = chart_space(&corner, height, &functions, &lists, &shapes)?;
        bar_chart(&sheet, &area, &name, width, height)
    })
}

fn chart_space(
    cell: &Object,
    height: i32,
    functions: &Object,
    lists: &Object,
    shapes: &Object,
) -> Result<(f64, f64), String> {
    // All supported bar charts have two columns. An adjacent floating chart
    // will not expand the source table.
    let slot = cell
        .object("Offset", &mut [0.into(), 2.into()])?
        .object("Resize", &mut [(height + 5).max(18).into(), 10.into()])?;
    check_space(&slot, functions, lists, shapes, false)?;
    let w = (slot.number("Width")? - 16.0).min(420.0);
    let h = slot
        .number("Height")?
        .min((height as f64 * 16.0 + 80.0).max(240.0));
    if w < 260.0 || h < 170.0 {
        return Err("excel_chart_space_required".into());
    }
    Ok((w, h))
}

fn check_space(
    area: &Object,
    functions: &Object,
    lists: &Object,
    shapes: &Object,
    writes_cells: bool,
) -> Result<(), String> {
    // CountA alone misses blank cells in an existing table and floating shapes.
    // Include touching table edges because Excel can auto-expand into a write.
    let left = area.number("Left")?;
    let top = area.number("Top")?;
    let right = left + area.number("Width")?;
    let bottom = top + area.number("Height")?;
    for (objects, table) in [(lists, true), (shapes, false)] {
        for i in 1..=objects.number("Count")? as i32 {
            area.0.action.check_start()?;
            let obj = objects.dispatch(
                "Item",
                DISPATCH_PROPERTYGET | DISPATCH_METHOD,
                &mut [i.into()],
            )?;
            let bounds = if table {
                obj.object("Range", &mut [])?
            } else {
                obj
            };
            let x = bounds.number("Left")?;
            let y = bounds.number("Top")?;
            let gap = if table && writes_cells { 0.1 } else { 0.0 };
            if x < right + gap
                && y < bottom + gap
                && x + bounds.number("Width")? > left - gap
                && y + bounds.number("Height")? > top - gap
            {
                return Err("excel_clear_space_required".into());
            }
        }
    }
    let count = functions.invoke("CountA", DISPATCH_METHOD, &mut [area.reference()])?;
    if f64::try_from(&count) != Ok(0.0) || !area.is_false("MergeCells")? {
        return Err("excel_empty_range_required".into());
    }
    Ok(())
}

fn bar_chart(
    sheet: &Object,
    area: &Object,
    title: &str,
    width: f64,
    height: f64,
) -> Result<(), String> {
    let left = area.number("Left")? + area.number("Width")? + 16.0;
    let top = area.number("Top")?;
    let charts = sheet.dispatch("ChartObjects", DISPATCH_METHOD, &mut [])?;
    let frame = charts.dispatch(
        "Add",
        DISPATCH_METHOD,
        &mut [left.into(), top.into(), width.into(), height.into()],
    )?;
    let chart = frame.object("Chart", &mut [])?;
    chart.put("ChartType", 57.into())?; // xlBarClustered
    chart.invoke(
        "SetSourceData",
        DISPATCH_METHOD,
        &mut [area.reference(), 2.into()],
    )?; // xlColumns
    chart.put("HasLegend", false.into())?;
    chart.put("HasTitle", true.into())?;
    chart
        .object("ChartTitle", &mut [])?
        .put("Text", title.into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use windows::Win32::System::Ole::{SafeArrayGetElement, SafeArrayGetUBound};
    use windows::Win32::System::Variant::{VT_BSTR, VT_R8};

    #[test]
    fn chart_uses_only_the_space_after_the_table_has_resized() {
        let occupied = Err("excel_clear_space_required".to_string());
        assert_eq!(
            write_with_chart_space(|| occupied.clone(), || panic!("must not edit")),
            occupied
        );
        let initial = Ok((400.0, 240.0));
        for (after, expected) in [
            (occupied, Err("excel_table_inserted_no_chart".to_string())),
            (Ok((360.0, 220.0)), Ok((360.0, 220.0))),
        ] {
            let written = std::cell::Cell::new(false);
            let result = write_with_chart_space(
                || {
                    if written.get() {
                        after.clone()
                    } else {
                        initial.clone()
                    }
                },
                || {
                    written.set(true);
                    Ok(())
                },
            );
            assert_eq!(result, expected);
        }
    }

    #[test]
    fn non_square_array_has_one_based_rows_then_columns_and_typed_values() {
        let rows = [
            vec![json!("001"), json!(1)],
            vec![json!("1/2"), json!(-2.75)],
        ];
        let values = table_values(&["Name".into(), "Score".into()], &rows).unwrap();
        assert_eq!(values.vt(), VT_ARRAY | VT_VARIANT);
        unsafe {
            let array = values.Anonymous.Anonymous.Anonymous.parray;
            assert_eq!(SafeArrayGetUBound(array, 1).unwrap(), 3);
            assert_eq!(SafeArrayGetUBound(array, 2).unwrap(), 2);
            let get = |row, col| {
                let mut cell = VARIANT::default();
                SafeArrayGetElement(
                    array,
                    [row, col].as_ptr(),
                    std::ptr::from_mut(&mut cell).cast(),
                )
                .unwrap();
                cell
            };
            for (row, col, expected) in [(1, 2, "'Score"), (2, 1, "'001"), (3, 1, "'1/2")] {
                let cell = get(row, col);
                assert_eq!(cell.vt(), VT_BSTR);
                assert_eq!(
                    cell.Anonymous.Anonymous.Anonymous.bstrVal.to_string(),
                    expected
                );
            }
            let number = get(3, 2);
            assert_eq!(number.vt(), VT_R8);
            assert_eq!(f64::try_from(&number).unwrap(), -2.75);
        }
    }

    #[test]
    fn rejects_formula_prefixes_in_all_text_and_malformed_cells() {
        let headers = ["Day".into(), "Count".into()];
        let rows = [vec![json!("Tue"), json!(-1)]];
        assert!(validate(&headers, &rows, Some("Sales")).is_ok());
        for s in ["=1+1", " +2", "-3", "@SUM", "a\tb", "a\0b", " "] {
            assert!(validate(&[s.into(), "B".into()], &rows, None).is_err());
            assert!(validate(&headers, &rows, Some(s)).is_err());
            assert!(validate(&headers, &[vec![json!(s), json!(0)]], None).is_err());
        }
        for bad in [
            json!(false),
            json!(null),
            json!([]),
            json!({}),
            json!("x".repeat(257)),
        ] {
            assert!(validate(&headers, &[vec![bad, json!(0)]], None).is_err());
        }
    }

    #[test]
    fn requires_unique_headers_rectangular_data_and_numeric_bar_values() {
        let headers = ["A".into(), "B".into()];
        let rows = [vec![json!("X"), json!("100")]];
        assert!(validate(&headers, &rows, None).is_ok());
        assert!(validate(&headers, &rows, Some("Score")).is_err());
        assert!(validate(&["A".into(), " a ".into()], &rows, None).is_err());
        assert!(validate(&headers, &[vec![json!("X")]], None).is_err());
        assert!(validate(&headers, &[], None).is_err());
        assert!(validate(&headers, &vec![rows[0].clone(); 101], None).is_err());
    }
}
