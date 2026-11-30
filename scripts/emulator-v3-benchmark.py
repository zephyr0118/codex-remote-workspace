"""Measure a debug APK on an explicitly selected, paired fixture emulator."""

import argparse
import csv
import hashlib
import json
import math
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "local.codex.remote.debug"
FIXTURE_CHAT = "检查 USB 预览连接"
END_OF_REPLY = "这行用于在 Android 上确认流式回复结束。"
HIERARCHY = "/data/local/tmp/codex-v3-benchmark.xml"


def percentile(values, fraction):
    ordered = sorted(values)
    return round(ordered[math.ceil(len(ordered) * fraction) - 1], 2)


def frame_summary(frames, memory):
    times = []
    for section in frames.split("---PROFILEDATA---")[1::2]:
        for row in csv.DictReader(section.strip().splitlines()):
            if row.get("Flags") != "0" or not row.get("FrameCompleted", "").isdigit():
                continue
            milliseconds = (int(row["FrameCompleted"]) - int(row["IntendedVsync"])) / 1_000_000
            if 0 < milliseconds < 60_000:
                times.append(milliseconds)
    if not times:
        raise RuntimeError("No valid application frames to measure")

    def counter(pattern, report):
        match = re.search(pattern, report)
        return int(match[1]) if match else None

    return {
        "frames": len(times),
        "p50": percentile(times, .50),
        "p95": percentile(times, .95),
        "p99": percentile(times, .99),
        "jank": counter(r"Janky frames:\s*(\d+)", frames),
        "rendered": counter(r"Total frames rendered:\s*(\d+)", frames),
        "pssKiB": counter(r"TOTAL PSS:\s*(\d+)", memory),
    }


class FixtureDevice:
    def __init__(self, adb, serial):
        self.command = [adb, "-s", serial]

    def run(self, *args):
        return subprocess.check_output(self.command + list(args), stderr=subprocess.STDOUT, timeout=65)

    def find(self, label, *, exact=True, optional=False):
        for _ in range(1 if optional else 14):
            try:
                self.run("shell", "rm", "-f", HIERARCHY)
                self.run("shell", "uiautomator", "dump", HIERARCHY)
                xml = ET.fromstring(self.run("shell", "cat", HIERARCHY))
            except (subprocess.CalledProcessError, ET.ParseError):
                continue
            for node in xml.iter("node"):
                attributes = (node.get("text", ""), node.get("content-desc", ""))
                if any(value == label if exact else label in value for value in attributes):
                    return node
        if not optional:
            raise RuntimeError(f"Missing fixture control: {label}")

    def tap(self, node):
        x, y, right, bottom = map(int, re.findall(r"\d+", node.get("bounds", "")))
        self.run("shell", "input", "tap", str((x + right) // 2), str((y + bottom) // 2))

    def press(self, label):
        self.tap(self.find(label))


def benchmark(config):
    device = FixtureDevice(config.adb, config.serial)
    if device.run("shell", "getprop", "ro.kernel.qemu").strip() != b"1":
        raise RuntimeError("The benchmark requires an emulator")
    badging = subprocess.check_output([config.aapt, "dump", "badging", str(config.apk)], timeout=30).decode(errors="replace")
    if f"package: name='{PACKAGE}'" not in badging or "application-debuggable" not in badging:
        raise RuntimeError("Provide the isolated debug APK")
    config.output.mkdir(parents=True, exist_ok=False)
    device.run("install", "-r", str(config.apk))
    component = f"{PACKAGE}/local.codex.remote.MainActivity"
    result = {
        "sha256": hashlib.sha256(config.apk.read_bytes()).hexdigest(),
        "apkBytes": config.apk.stat().st_size,
        "coldMs": [],
        "coldWithoutDuration": [],
        "streams": [],
        "complete": False,
    }

    def save_result():
        if result["coldMs"]:
            for name, fraction in (("coldP50", .50), ("coldP95", .95), ("coldP99", .99)):
                result[name] = percentile(result["coldMs"], fraction)
        (config.output / "summary.json").write_text(json.dumps(result, indent=2), encoding="utf-8")

    save_result()
    for index in range(config.cold_samples):
        device.run("shell", "am", "force-stop", PACKAGE)
        report = device.run("shell", "am", "start", "-W", "-n", component).decode()
        (config.output / f"startup-{index+1:02}.txt").write_text(report, encoding="utf-8")
        duration = re.search(r"TotalTime:\s*(\d+)", report)
        if duration is None or "LaunchState: COLD" not in report:
            result["coldWithoutDuration"].append(index + 1)
            save_result()
            print(f"Cold start {index+1}: no measured duration; see startup log", flush=True)
            continue
        result["coldMs"].append(int(duration[1]))
        save_result()
        print(f"Cold start {index+1}: {duration[1]} ms", flush=True)
    if config.stream_samples:
        if not config.cold_samples:
            device.run("shell", "am", "force-stop", PACKAGE)
            device.run("shell", "am", "start", "-W", "-n", component)
        benchmark_streams(config, device, result["streams"], save_result)
    result["complete"] = not result["coldWithoutDuration"]
    save_result()


def benchmark_streams(config, device, streams, save_result):
    if device.find(config.profile, exact=False, optional=True) is None:
        device.press("打开导航")
        device.find(config.profile, exact=False)
        device.press("关闭导航")
    existing = device.find(config.fixture_chat, optional=True)
    if existing is None:
        device.press("搜索会话")
        device.run("shell", "input", "text", config.search_query)
        existing = device.find(config.fixture_chat)
    device.tap(existing)
    for index in range(config.stream_samples):
        device.find("桌面已连接", exact=False)
        device.press("新建会话")
        device.find("开始和 Codex 对话")
        device.press("给 Codex 发消息")
        device.run("shell", "input", "text", "preview-markdown")
        send = device.find("发送消息")
        device.run("shell", "dumpsys", "gfxinfo", PACKAGE, "reset")
        device.tap(send)
        time.sleep(8)
        frames = device.run("shell", "dumpsys", "gfxinfo", PACKAGE, "framestats").decode()
        memory = device.run("shell", "dumpsys", "meminfo", PACKAGE).decode()
        (config.output / f"frames-{index+1:02}.txt").write_text(frames, encoding="utf-8")
        (config.output / f"memory-{index+1:02}.txt").write_text(memory, encoding="utf-8")
        device.find(END_OF_REPLY, exact=False)
        streams.append(frame_summary(frames, memory))
        save_result()
        print(f"Stream {index+1}: {streams[-1]}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--aapt", default="aapt")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--profile", required=True, help="Name of the isolated preview pairing")
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path, help="New output directory")
    parser.add_argument("--cold-samples", type=int, default=20)
    parser.add_argument("--stream-samples", type=int, default=3)
    parser.add_argument("--fixture-chat", default=FIXTURE_CHAT, help="Exact title of a synthetic conversation")
    parser.add_argument("--search-query", default="USB", help="ASCII search term for locating the fixture when it is off screen")
    settings = parser.parse_args()
    if (not re.fullmatch(r"emulator-\d+", settings.serial)
            or min(settings.cold_samples, settings.stream_samples) < 0
            or settings.cold_samples + settings.stream_samples == 0):
        parser.error("Select a dedicated emulator and at least one sample")
    if not re.fullmatch(r"[\w.-]+", settings.search_query, re.ASCII):
        parser.error("Choose one ASCII search term containing letters, digits, periods, underscores or hyphens")
    benchmark(settings)


if __name__ == "__main__":
    main()
