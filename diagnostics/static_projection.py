"""Replay SDK static captures through the v0.1.7 projection. Pixel coordinates: right/down."""
import argparse
from pathlib import Path
import numpy as np

F = 1920 * 1.2
DEPLOYED = 0.0656

def load(run):
    a = np.genfromtxt(run / "sdk-POSE.csv", delimiter=",", names=True)
    raw = np.genfromtxt(run / "sdk-RAW.csv", delimiter=",", names=True)
    t = (a["host_ns"] - a["host_ns"][0]) / 1e9
    angles = np.rad2deg(np.unwrap(np.deg2rad(np.column_stack([a[f"d{i}"] for i in range(3)])), axis=0))
    temp = raw["d9"]
    if len(t) < 3 or t[-1] < 60 or np.any(np.diff(t) <= 0) or not np.all(np.isfinite(angles)):
        raise ValueError(f"Malformed/short POSE capture: {run}")
    return t, angles, temp

def rotation(angles):
    roll, pitch, yaw = np.deg2rad(angles).T
    # PoseProjection.viaSdk: flips pitch; rotation: negates yaw.
    cr, sr = np.cos(roll), np.sin(roll)
    cp, sp = np.cos(pitch), -np.sin(pitch)
    cy, sy = np.cos(yaw), -np.sin(yaw)
    return np.stack((cy*cr+sy*sp*sr, -cy*sr+sy*sp*cr, sy*cp,
                     cp*sr, cp*cr, -sp,
                     -sy*cr+cy*sp*sr, sy*sr+cy*sp*cr, cy*cp), axis=1).reshape(-1,3,3)

def projection(angles):
    r = rotation(angles)
    v = np.einsum("nji,j->ni", r, r[0, :, 2])
    if np.any(v[:, 2] <= .15):
        raise ValueError("Center outside visible depth in static capture")
    return F * v[:, :2] / v[:, 2:3]

def check():
    np.testing.assert_allclose(projection([[0,0,0],[0,0,0]]),0,atol=1e-9)
    x,y = projection([[0,0,0],[0,1,1]])[-1]
    assert 39 < x < 42 and -42 < y < -39

def score(t, angles, name, speeds):
    corrected = angles - t[:,None] * speeds
    xy = projection(corrected)
    end = xy[-1]; peak = np.max(np.abs(xy),axis=0)
    print(f"  {name:16} end {end[0]:+7.2f} {end[1]:+7.2f} px; peak {peak[0]:.2f} {peak[1]:.2f} px")

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("runs", type=Path, nargs="+")
    args = p.parse_args()
    check()
    for run in args.runs:
        t,a,temp=load(run)
        train=(t>=10)&(t<30); test=t>=30
        b=np.polyfit(t[train],a[train],1)[0]; bt=np.polyfit(t[test],a[test],1)[0]
        print(f"{run.name}: frame count {len(t)}, {t[-1]:.2f}s; RAW temperature field {np.min(temp):.2f} to {np.max(temp):.2f} (last {temp[-1]:.2f})")
        print("  fit 10-30s",np.round(b,6),"later slope",np.round(bt,6),"angle delta from 30s",np.round(a[-1]-a[test][0],6))
        print(" Full capture from first sample:")
        score(t,a,"no correction",[0,0,0])
        score(t,a,"deployed yaw",[0,0,DEPLOYED])
        t2=t[test]-t[test][0];a2=a[test]
        print(f" Holdout {t2[-1]:.2f}s, recentered at 30s:")
        score(t2,a2,"no correction",[0,0,0])
        score(t2,a2,"deployed yaw",[0,0,DEPLOYED])
        score(t2,a2,"local yaw fit",[0,0,b[2]])
        score(t2,a2,"local 3-axis fit",b)
if __name__=="__main__":
    main()
