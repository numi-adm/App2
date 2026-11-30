//! Rust port of bot_core.c — C ABI ให้ JNI เรียกได้เหมือนเดิม
//! ภาพทุกภาพเป็น RGBA 4 ไบต์ต่อพิกเซล (ตาม native_core.c / AutoHoldBot.Frame)

use std::os::raw::{c_double, c_int, c_uchar, c_uint};

#[repr(C)]
pub struct BotRect {
    pub x1: c_int,
    pub y1: c_int,
    pub x2: c_int,
    pub y2: c_int,
}

/// กัน w*h ล้นจน index int ทับheap (เหมือน safe_pixel_count() เดิม)
fn safe_pixel_count(w: c_int, h: c_int) -> Option<usize> {
    if w <= 0 || h <= 0 {
        return None;
    }
    let n = (w as u64) * (h as u64);
    if n == 0 || n > i32::MAX as u64 {
        None
    } else {
        Some(n as usize)
    }
}

#[inline]
fn lum(r: u8, g: u8, b: u8) -> u8 {
    ((77u32 * r as u32 + 150u32 * g as u32 + 29u32 * b as u32) >> 8) as u8
}

fn to_gray(rgba: &[u8]) -> Vec<u8> {
    let n = rgba.len() / 4;
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        let o = i * 4;
        out.push(lum(rgba[o], rgba[o + 1], rgba[o + 2]));
    }
    out
}

/// เฉลี่ยบล็อก d x d -> ภาพย่อ (หาตำแหน่งคร่าว ๆ ก่อน refine)
fn downsample_gray(g: &[u8], w: usize, h: usize, d: usize, ow: usize, oh: usize) -> Vec<u8> {
    let mut out = vec![0u8; ow * oh];
    for y in 0..oh {
        let sy0 = y * d;
        let sy1 = (sy0 + d).min(h);
        for x in 0..ow {
            let sx0 = x * d;
            let sx1 = (sx0 + d).min(w);
            let mut sum = 0u32;
            let mut cnt = 0u32;
            for yy in sy0..sy1 {
                for xx in sx0..sx1 {
                    sum += g[yy * w + xx] as u32;
                    cnt += 1;
                }
            }
            out[y * ow + x] = if cnt == 0 { 0 } else { (sum / cnt) as u8 };
        }
    }
    out
}

/// NCC แบบ TM_CCOEFF_NORMED ในกรอบที่กำหนด
fn ncc_scan(
    g: &[u8],
    gw: usize,
    gh: usize,
    t: &[u8],
    tw: usize,
    th: usize,
    mut x0: i32,
    mut x1: i32,
    mut y0: i32,
    mut y1: i32,
) -> (f64, i32, i32) {
    if tw == 0 || th == 0 || tw > gw || th > gh {
        return (0.0, 0, 0);
    }
    if x0 < 0 {
        x0 = 0;
    }
    if y0 < 0 {
        y0 = 0;
    }
    let max_x = (gw - tw) as i32;
    let max_y = (gh - th) as i32;
    if x1 > max_x {
        x1 = max_x;
    }
    if y1 > max_y {
        y1 = max_y;
    }
    if x0 > x1 || y0 > y1 {
        return (0.0, x0, y0);
    }

    let tsize = (tw * th) as f64;
    let mut tsum = 0.0f64;
    let mut tsum2 = 0.0f64;
    for &v in t.iter().take(tw * th) {
        let v = v as f64;
        tsum += v;
        tsum2 += v * v;
    }
    let tmean = tsum / tsize;
    let tvar = tsum2 - tsize * tmean * tmean;
    if tvar <= 1e-6 {
        return (0.0, x0, y0);
    }

    let mut best = 0.0f64;
    let mut bestx = x0;
    let mut besty = y0;

    for y in y0..=y1 {
        for x in x0..=x1 {
            let mut sum = 0.0f64;
            let mut sum2 = 0.0f64;
            let mut cross = 0.0f64;
            for j in 0..th {
                let row = (y as usize + j) * gw + x as usize;
                for i in 0..tw {
                    // ช่วงนี้ validate แล้วตอน clamp ด้านบน — get_unchecked กัน bounds-check ในลูปร้อน
                    let v = unsafe { *g.get_unchecked(row + i) } as f64;
                    let tv = unsafe { *t.get_unchecked(j * tw + i) } as f64;
                    sum += v;
                    sum2 += v * v;
                    cross += v * tv;
                }
            }
            let mean = sum / tsize;
            let var = sum2 - tsize * mean * mean;
            if var <= 1e-6 {
                continue;
            }
            let score = (cross - tsize * mean * tmean) / (var * tvar).sqrt();
            if score > best {
                best = score;
                bestx = x;
                besty = y;
            }
        }
    }
    (best, bestx, besty)
}

/// คะแนน NCC สูงสุด + ตำแหน่งที่เจอ (เขียนลง out_rect)
#[no_mangle]
pub extern "C" fn bot_match_template(
    img: *const c_uchar,
    w: c_int,
    h: c_int,
    tpl: *const c_uchar,
    tw: c_int,
    th: c_int,
    step: c_int,
    out_rect: *mut BotRect,
) -> c_double {
    if img.is_null() || tpl.is_null() || out_rect.is_null() {
        return 0.0;
    }
    let (n, tn) = match (safe_pixel_count(w, h), safe_pixel_count(tw, th)) {
        (Some(n), Some(tn)) => (n, tn),
        _ => return 0.0,
    };
    let nbytes = match (n.checked_mul(4), tn.checked_mul(4)) {
        (Some(a), Some(b)) => (a, b),
        _ => return 0.0,
    };
    let wu = w as usize;
    let hu = h as usize;
    let twu = tw as usize;
    let thu = th as usize;
    let img = unsafe { std::slice::from_raw_parts(img, nbytes.0) };
    let tpl = unsafe { std::slice::from_raw_parts(tpl, nbytes.1) };

    let g = to_gray(img);
    let gt = to_gray(tpl);

    let mut d = if step < 1 { 1 } else { step };
    if d > 2 {
        d = 2;
    }
    if tw < 24 || th < 24 {
        d = 1;
    }
    let d = d as usize;

    let dw = (wu + d - 1) / d;
    let dh = (hu + d - 1) / d;
    let mut dtw = (twu / d).max(1);
    let mut dth = (thu / d).max(1);
    if dtw > dw {
        dtw = dw;
    }
    if dth > dh {
        dth = dh;
    }

    let (score, bx, by) = if d == 1 || dtw < 4 || dth < 3 {
        ncc_scan(
            &g, wu, hu, &gt, twu, thu,
            0, (wu - twu) as i32, 0, (hu - thu) as i32,
        )
    } else {
        let dg = downsample_gray(&g, wu, hu, d, dw, dh);
        let dt = downsample_gray(&gt, twu, thu, d, dtw, dth);
        let (coarse, cx, cy) = ncc_scan(
            &dg, dw, dh, &dt, dtw, dth,
            0, (dw - dtw) as i32, 0, (dh - dth) as i32,
        );
        if coarse <= 0.0 {
            (0.0, 0, 0)
        } else {
            let rad = (2 * d + 2) as i64;
            let max_x = (wu - twu) as i64;
            let max_y = (hu - thu) as i64;
            let rx0 = (cx as i64 * d as i64 - rad).max(0).min(max_x) as i32;
            let rx1 = (cx as i64 * d as i64 + rad).max(0).min(max_x) as i32;
            let ry0 = (cy as i64 * d as i64 - rad).max(0).min(max_y) as i32;
            let ry1 = (cy as i64 * d as i64 + rad).max(0).min(max_y) as i32;
            ncc_scan(&g, wu, hu, &gt, twu, thu, rx0, rx1, ry0, ry1)
        }
    };

    unsafe {
        *out_rect = BotRect {
            x1: bx,
            y1: by,
            x2: bx + tw,
            y2: by + th,
        };
    }
    score
}

#[inline]
fn color_match(px: &[u8], idx: usize, tr: i32, tg: i32, tb: i32, tol: i32) -> bool {
    let o = idx * 4;
    let dr = px[o] as i32 - tr;
    let dg = px[o + 1] as i32 - tg;
    let db = px[o + 2] as i32 - tb;
    (-tol..=tol).contains(&dr)
        && (-tol..=tol).contains(&dg)
        && (-tol..=tol).contains(&db)
}

/// หากลุ่มพิกเซลสีที่ใหญ่ที่สุด (BFS 8 ทิศ) คืนพื้นที่ + จุดศูนย์กลาง
#[no_mangle]
pub extern "C" fn bot_find_color(
    img: *const c_uchar,
    w: c_int,
    h: c_int,
    rgb: c_uint,
    tol: c_int,
    min_area: c_int,
    out_x: *mut c_int,
    out_y: *mut c_int,
) -> c_int {
    if img.is_null() || out_x.is_null() || out_y.is_null() {
        return 0;
    }
    let n = match safe_pixel_count(w, h) {
        Some(n) => n,
        None => return 0,
    };
    let wu = w as usize;
    let hu = h as usize;
    let nbytes = match n.checked_mul(4) {
        Some(v) => v,
        None => return 0,
    };
    let img = unsafe { std::slice::from_raw_parts(img, nbytes) };
    let tol = tol.max(0);
    let min_area = min_area.max(1);
    let tr = ((rgb >> 16) & 0xFF) as i32;
    let tg = ((rgb >> 8) & 0xFF) as i32;
    let tb = (rgb & 0xFF) as i32;

    let mut seen = vec![0u8; n];
    let mut queue: Vec<usize> = Vec::with_capacity(n);
    let mut best_area = 0i32;
    let mut best_cx = 0i32;
    let mut best_cy = 0i32;

    for sy in 0..hu {
        for sx in 0..wu {
            let start = sy * wu + sx;
            if seen[start] != 0 {
                continue;
            }
            if !color_match(img, start, tr, tg, tb, tol) {
                seen[start] = 1;
                continue;
            }

            queue.clear();
            queue.push(start);
            seen[start] = 1;
            let (mut left, mut right) = (sx as i32, sx as i32);
            let (mut top, mut bottom) = (sy as i32, sy as i32);
            let mut area = 0i32;
            let mut head = 0usize;

            while head < queue.len() {
                let cur = queue[head];
                head += 1;
                let cy = (cur / wu) as i32;
                let cx = (cur - cy as usize * wu) as i32;
                area += 1;
                if cx < left {
                    left = cx;
                }
                if cx > right {
                    right = cx;
                }
                if cy < top {
                    top = cy;
                }
                if cy > bottom {
                    bottom = cy;
                }

                for dy in -1i32..=1 {
                    let ny = cy + dy;
                    if ny < 0 || ny >= hu as i32 {
                        continue;
                    }
                    for dx in -1i32..=1 {
                        if dx == 0 && dy == 0 {
                            continue;
                        }
                        let nx = cx + dx;
                        if nx < 0 || nx >= wu as i32 {
                            continue;
                        }
                        let ni = ny as usize * wu + nx as usize;
                        if seen[ni] != 0 {
                            continue;
                        }
                        if !color_match(img, ni, tr, tg, tb, tol) {
                            seen[ni] = 1;
                            continue;
                        }
                        seen[ni] = 1;
                        queue.push(ni);
                    }
                }
            }

            if area > best_area {
                best_area = area;
                best_cx = (left + right) / 2;
                best_cy = (top + bottom) / 2;
            }
        }
    }

    if best_area < min_area {
        return 0;
    }
    unsafe {
        *out_x = best_cx;
        *out_y = best_cy;
    }
    best_area
}

/// ตัด ROI: คืน 1 ถ้าใช้ได้ พร้อม offset และขนาดใหม่
#[no_mangle]
pub extern "C" fn bot_apply_roi(
    w: c_int,
    h: c_int,
    roi: *const c_int,
    ox: *mut c_int,
    oy: *mut c_int,
    cw: *mut c_int,
    ch: *mut c_int,
) -> c_int {
    if roi.is_null() || ox.is_null() || oy.is_null() || cw.is_null() || ch.is_null() {
        return 0;
    }
    let r = unsafe { std::slice::from_raw_parts(roi, 4) };
    let x1 = r[0].max(0);
    let y1 = r[1].max(0);
    let x2 = r[2].min(w).max(0);
    let y2 = r[3].min(h).max(0);
    if x2 <= x1 || y2 <= y1 || x1 >= w || y1 >= h {
        return 0;
    }
    unsafe {
        *ox = x1;
        *oy = y1;
        *cw = x2 - x1;
        *ch = y2 - y1;
    }
    1
}
