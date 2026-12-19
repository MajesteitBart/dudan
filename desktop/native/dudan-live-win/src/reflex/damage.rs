//! Use the same duplication surface as snapshots and the screen stream. A move
//! invalidates both ends. Copy final pixels from the acquired texture so overlap
//! order never matters. Missing or excessive metadata falls back to a full copy.
use windows::Win32::Foundation::RECT;
use windows::Win32::Graphics::Dxgi::{IDXGIOutputDuplication, DXGI_OUTDUPL_MOVE_RECT};

pub(crate) fn regions(dupl: &IDXGIOutputDuplication, width: u32, height: u32) -> Option<Vec<RECT>> {
    let mut dirty = [RECT::default(); 64];
    let mut moves = [DXGI_OUTDUPL_MOVE_RECT::default(); 32];
    let (mut dirty_bytes, mut move_bytes) = (0, 0);
    unsafe {
        dupl.GetFrameMoveRects(
            std::mem::size_of_val(&moves) as u32,
            moves.as_mut_ptr(),
            &mut move_bytes,
        )
        .ok()?;
        dupl.GetFrameDirtyRects(
            std::mem::size_of_val(&dirty) as u32,
            dirty.as_mut_ptr(),
            &mut dirty_bytes,
        )
        .ok()?;
    }
    damage(
        dirty.get(..dirty_bytes as usize / std::mem::size_of::<RECT>())?,
        moves.get(..move_bytes as usize / std::mem::size_of::<DXGI_OUTDUPL_MOVE_RECT>())?,
        width,
        height,
    )
}

fn damage(
    dirty: &[RECT],
    moves: &[DXGI_OUTDUPL_MOVE_RECT],
    width: u32,
    height: u32,
) -> Option<Vec<RECT>> {
    let mut regions = dirty.to_vec();
    for m in moves {
        let d = m.DestinationRect;
        let p = m.SourcePoint;
        regions.push(d);
        regions.push(RECT {
            left: p.x,
            top: p.y,
            right: p.x.checked_add(d.right.checked_sub(d.left)?)?,
            bottom: p.y.checked_add(d.bottom.checked_sub(d.top)?)?,
        });
    }
    if regions.is_empty()
        || regions.iter().any(|r| {
            r.left < 0
                || r.top < 0
                || r.left >= r.right
                || r.top >= r.bottom
                || r.right as u32 > width
                || r.bottom as u32 > height
        })
    {
        return None;
    }
    Some(regions)
}

#[cfg(test)]
mod tests {
    use super::*;
    use windows::Win32::Foundation::POINT;

    #[test]
    fn copied_pixels_cover_both_sides_of_moves_and_fall_back_for_bad_metadata() {
        let dst = RECT {
            left: 10,
            top: 5,
            right: 60,
            bottom: 55,
        };
        let moved = DXGI_OUTDUPL_MOVE_RECT {
            SourcePoint: POINT { x: 20, y: 10 },
            DestinationRect: dst,
        };
        let regions = damage(&[dst], &[moved], 70, 60).unwrap();
        assert_eq!(
            regions,
            vec![
                dst,
                dst,
                RECT {
                    left: 20,
                    top: 10,
                    right: 70,
                    bottom: 60
                }
            ]
        );
        assert!(damage(&[], &[moved], 69, 60).is_none());
        assert!(damage(&[], &[], 70, 60).is_none());
    }
}
