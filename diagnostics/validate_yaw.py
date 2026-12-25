"""PMSW static yaw holdout: fit only an early window, score later samples."""
import argparse
from pathlib import Path

import numpy as np


def read_pose(path):
    a = np.genfromtxt(path, delimiter=",", names=True)
    if "start_s" in a.dtype.names:
        t, yaw = a["start_s"], a["yaw_deg"]
    elif "d2" in a.dtype.names:
        t, yaw = a["host_ns"] / 1e9, a["d2"]
    else:
        t = a["host_ns"] / 1e9
        q = np.array([a[k] for k in ("w", "x", "y", "z")])
        norm = np.linalg.norm(q, axis=0)
        if np.any(~np.isfinite(norm) | (np.abs(norm - 1) > .02)):
            raise ValueError(f"Invalid quaternion in {path}")
        w, x, y, z = q / norm
        yaw = np.rad2deg(np.arctan2(2 * (w*y + x*z), 1 - 2 * (x*x + y*y)))
    t, yaw = np.atleast_1d(t), np.atleast_1d(yaw)
    if len(t) < 2 or not np.isfinite(t).all() or not np.isfinite(yaw).all() or np.any(np.diff(t) <= 0):
        raise ValueError(f"Invalid samples or non-increasing times in {path}")
    return t - t[0], np.rad2deg(np.unwrap(np.deg2rad(yaw)))


def slope(t, yaw, start, stop):
    m = (t >= start) & (t < stop)
    if m.sum() < 3 or t[-1] < stop - .05:
        raise ValueError("Capture does not cover the calibration window")
    return np.polyfit(t[m], yaw[m], 1)[0]


def evaluate(t, yaw, bias, start):
    m = t >= start
    if m.sum() < 3:
        raise ValueError("Need at least three held-out samples")
    t, yaw = t[m], yaw[m]
    original = yaw - yaw[0]
    corrected = original - bias * (t - t[0])
    return t[-1]-t[0], original[-1], corrected[-1], np.abs(original).max(), np.abs(corrected).max()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("pose", nargs="+", type=Path)
    p.add_argument("--fit-from", type=Path, help="Use a separate capture for calibration")
    p.add_argument("--cal-start", type=float, default=10)
    p.add_argument("--cal-end", type=float, default=30)
    p.add_argument("--score-start", type=float)
    args = p.parse_args()
    start = args.score_start if args.score_start is not None else args.cal_end
    if args.cal_start < 0 or args.cal_end <= args.cal_start or start < 0:
        p.error("Invalid time window")
    if any(args.fit_from and x.resolve() == args.fit_from.resolve() for x in args.pose) or (not args.fit_from and start < args.cal_end):
        p.error("Calibration and scoring must not overlap")
    for path in args.pose:
        t, yaw = read_pose(path)
        train = read_pose(args.fit_from) if args.fit_from else (t, yaw)
        bias = slope(*train, args.cal_start, args.cal_end)
        span, raw, corrected, raw_max, corrected_max = evaluate(t, yaw, bias, start)
        print(f"{path.name}: bias {bias:+.5f} deg/s, holdout {span:.2f}s; "
              f"end {raw:+.4f} -> {corrected:+.4f} deg; "
              f"peak abs {raw_max:.4f} -> {corrected_max:.4f} deg")


if __name__ == "__main__":
    main()
