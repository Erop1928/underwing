"""Feeds the emulator a real-time GPS track: fly.py seconds lat lon bearing m/s"""
import math, subprocess, sys, time
n, lat, lon, b, v = int(sys.argv[1]), *map(float, sys.argv[2:6])
for i in range(n):
    subprocess.run(["adb", "-s", "emulator-5580", "emu", "geo", "fix", f"{lon:.6f}", f"{lat:.6f}", "10900", "12", f"{v*1.944:.0f}"], capture_output=True)
    lat += v * math.cos(math.radians(b)) / 111200; lon += v * math.sin(math.radians(b)) / 111200 / math.cos(math.radians(lat)); time.sleep(.9)
