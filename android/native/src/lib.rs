use jni::objects::{JClass, JFloatArray};
use jni::sys::jfloat;
use jni::JNIEnv;
use std::f32::consts::{PI, TAU};
use std::sync::OnceLock;

const POINTS: usize = 72;
const GRAINS: usize = 84;
type Ray = (f32, f32, f32, f32, f32);
static RAYS: OnceLock<[Ray; POINTS]> = OnceLock::new();

fn rays() -> &'static [Ray; POINTS] {
    RAYS.get_or_init(|| std::array::from_fn(|i| {
        let angle = TAU * i as f32 / POINTS as f32 - PI / 2.0;
        (angle.cos(), angle.sin(), (9.0 * (angle + PI / 2.0)).cos(), (3.0 * angle).sin(), (3.0 * angle).cos())
    }))
}

fn frame(t: f32, tilt_x: f32, tilt_y: f32, energy: f32) -> [f32; POINTS * 2 + 4] {
    let mut data = [0.0; POINTS * 2 + 4];
    let energy = energy.clamp(0.0, 1.0);
    let (phase_sin, phase_cos) = (4.0 * t).sin_cos();
    for i in 0..POINTS {
        let (x, y, lobes, sin3, cos3) = rays()[i];
        let moving_wave = 0.036 * energy * (sin3 * phase_cos - cos3 * phase_sin);
        let radius = 0.77 + 0.12 * lobes + moving_wave;
        data[i * 2] = 0.5 + 0.49 * radius * x;
        data[i * 2 + 1] = 0.5 + 0.49 * radius * y;
    }
    data[POINTS * 2] = (tilt_x * 0.018).clamp(-0.035, 0.035);
    data[POINTS * 2 + 1] = (tilt_y * 0.018).clamp(-0.028, 0.028);
    let blink_phase = t.rem_euclid(5.4);
    data[POINTS * 2 + 2] = if blink_phase < 0.24 { 0.12 + 0.88 * ((blink_phase - 0.12).abs() / 0.12) } else { 1.0 };
    data[POINTS * 2 + 3] = 0.055 + energy * 0.018 * (0.5 + 0.5 * (t * 3.0).sin());
    data
}

fn grains() -> [f32; GRAINS * 3] {
    let mut out = [0.0; GRAINS * 3];
    let mut seed: u32 = 0x514f_4c54;
    for i in 0..GRAINS {
        seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
        let angle = TAU * (seed as f32 / u32::MAX as f32);
        seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
        let radius = 0.34 * (seed as f32 / u32::MAX as f32).sqrt();
        out[i * 3] = 0.5 + radius * angle.cos();
        out[i * 3 + 1] = 0.5 + radius * angle.sin();
        out[i * 3 + 2] = if i % 3 == 0 { 1.0 } else { 0.0 };
    }
    out
}

#[no_mangle]
pub extern "system" fn Java_chat_dclaze_tether_browser_JoltCore_frame(
    env: JNIEnv, _: JClass, target: JFloatArray, t: jfloat, x: jfloat, y: jfloat, energy: jfloat,
) {
    let _ = env.set_float_array_region(&target, 0, &frame(t, x, y, energy));
}

#[no_mangle]
pub extern "system" fn Java_chat_dclaze_tether_browser_JoltCore_grains(
    env: JNIEnv, _: JClass, target: JFloatArray,
) {
    let _ = env.set_float_array_region(&target, 0, &grains());
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn waves_really_deform_and_are_bounded() {
        let a = frame(0.0, 0.0, 0.0, 1.0);
        let b = frame(0.5, 0.0, 0.0, 1.0);
        assert!(a[..POINTS * 2].iter().zip(&b).any(|(x, y)| (x - y).abs() > 0.005));
        assert!(a[..POINTS * 2].iter().all(|v| *v > 0.0 && *v < 1.0));
    }
    #[test] fn still_shape_and_grains_are_deterministic() {
        assert_eq!(&frame(0.0, 0.0, 0.0, 0.0)[..POINTS * 2], &frame(2.0, 0.0, 0.0, 0.0)[..POINTS * 2]);
        assert_eq!(grains(), grains());
    }
    #[test] fn eyes_blink_and_gaze_follows_tilt() {
        let start = frame(0.0, -1.0, 1.0, 0.0);
        let closed = frame(0.12, 1.0, -1.0, 0.0);
        let open = frame(0.24, 1.0, -1.0, 0.0);
        assert!(start[POINTS * 2 + 2] > 0.99);
        assert!(closed[POINTS * 2 + 2] < 0.13);
        assert!(open[POINTS * 2 + 2] > 0.99);
        assert!(start[POINTS * 2] < 0.0 && closed[POINTS * 2] > 0.0);
        assert!(start[POINTS * 2 + 1] > 0.0 && closed[POINTS * 2 + 1] < 0.0);
    }
    #[test] fn cached_geometry_matches_direct_wave_calculation() {
        let t = 1.23;
        let actual = frame(t, 0.0, 0.0, 0.8);
        for i in 0..POINTS {
            let a = TAU * i as f32 / POINTS as f32 - PI / 2.0;
            let radius = 0.77 + 0.12 * (9.0 * (a + PI / 2.0)).cos() + 0.036 * 0.8 * (3.0 * a - 4.0 * t).sin();
            assert!((actual[i*2] - (0.5 + 0.49 * radius * a.cos())).abs() < 0.00001);
            assert!((actual[i*2+1] - (0.5 + 0.49 * radius * a.sin())).abs() < 0.00001);
        }
    }
}
