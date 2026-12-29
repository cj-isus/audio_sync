"""Run the opt-in Android pair test. Installs only the debug app and its instrumentation."""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import ipaddress
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor

PACKAGE = "ru.audiosynchronizer.debug"
TEST = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"
ROOT = Path(__file__).resolve().parent
ADB = shutil.which("adb")


def command(*args: str, timeout: int = 30, check: bool = True) -> str:
    if not ADB:
        raise RuntimeError("Установите Android Platform Tools и добавьте adb в PATH.")
    p = subprocess.run([ADB, *args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                       text=True, encoding="utf-8", errors="replace", timeout=timeout)
    if check and p.returncode:
        raise RuntimeError(p.stdout.strip())
    return p.stdout.strip()


def select_devices(a: str | None, b: str | None) -> tuple[str, str]:
    online = [x.split()[0] for x in command("devices").splitlines() if x.endswith("\tdevice")]
    if a or b:
        if a == b or a not in online or b not in online:
            raise RuntimeError("Передайте два разных доступных устройства через --host и --listener.")
        return a, b
    physical = [x for x in online if not x.startswith("emulator-")]
    if len(physical) != 2:
        raise RuntimeError("Подключите ровно два телефона с разрешённой отладкой по USB или задайте --host и --listener.")
    return physical[0], physical[1]


def install(serial: str, apk: Path, test: Path) -> None:
    for binary in (apk, test):
        result = command("-s", serial, "install", "-r", "-t", str(binary.resolve()), timeout=150)
        if "Success" not in result:
            raise RuntimeError(result)
    command("-s", serial, "shell", "am", "force-stop", PACKAGE)
    # Only the test's own status files are reset. Never clear application data.
    cleanup_events(serial)


def cleanup_events(serial: str) -> None:
    command("-s", serial, "shell", "run-as", PACKAGE, "rm", "-f",
            "files/pair-events", "files/pair-approve")


def invoke(serial: str, role: str, address: str | None = None, pin: str | None = None,
           interrupt_transfer: bool = False) -> str:
    extra = ["-e", "address", address, "-e", "pin", pin] if address and pin else []
    if interrupt_transfer:
        extra += ["-e", "interruptTransfer", "1"]
    return command("-s", serial, "shell", "am", "instrument", "-w", "-r", "-e", "pair", "1",
                   "-e", "class", f"ru.audiosynchronizer.PairTest#{role}", *extra, TEST,
                   timeout=660 if interrupt_transfer else 360)


def events(serial: str) -> list[str]:
    value = command("-s", serial, "shell", "run-as", PACKAGE, "cat", "files/pair-events", check=False)
    return [s for s in value.splitlines() if re.match(r"^[A-Z_]{3,}(?: |$)", s)]


def wait_event(serial: str, prefix: str, job, seconds: int = 90, companion=None) -> list[str]:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        for line in events(serial):
            if line.startswith(prefix + " "):
                return line.split()
            if line.startswith("FAIL"):
                raise RuntimeError(line)
        if job.done():
            raise RuntimeError("Тест остановился. " + job.result()[-1400:])
        if companion is not None and companion.done():
            raise RuntimeError("Другое устройство остановило тест. " + companion.result()[-1400:])
        time.sleep(0.45)
    raise RuntimeError("Нет ожидаемого события " + prefix)


def summary(lines: list[str]) -> dict:
    data = {}
    for line in lines:
        step, *fields = line.split()
        if step in ("LISTEN", "VERIFY"):
            continue
        if step == "HASH":
            data[step] = fields[0]
        elif step == "FAIL":
            data[step] = " ".join(fields)
        else:
            data[step] = {k: int(v) for k, v in (f.split("=", 1) for f in fields if "=" in f)}
    return data


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host")
    parser.add_argument("--listener")
    parser.add_argument("--address", help="IPv4 первого телефона, если у него несколько интерфейсов")
    parser.add_argument("--interrupt-transfer", action="store_true",
                        help="Проверить докачку после трёх разрывов и общую паузу при отказе аудиовыхода")
    parser.add_argument("--app", type=Path, default=ROOT/"audio-debug.apk")
    parser.add_argument("--tests", type=Path, default=ROOT/"audio-tests.apk")
    parser.add_argument("--results", type=Path, default=ROOT/"results")
    opts = parser.parse_args()
    if not opts.app.is_file() or not opts.tests.is_file():
        raise RuntimeError("Рядом с утилитой нужны audio-debug.apk и audio-tests.apk.")
    a, b = select_devices(opts.host, opts.listener)
    pair = [a, b]
    models = [command("-s", d, "shell", "getprop", "ro.product.model") for d in pair]
    if not any(d.startswith("emulator-") for d in pair):
        ids = [command("-s", d, "shell", "settings", "get", "secure", "android_id") for d in pair]
        if ids[0] == ids[1]:
            raise RuntimeError("Устройства совпадают. Отключите дублирующее подключение.")
    print("Первый телефон —", models[0], "  Второй —", models[1], flush=True)
    print("Будут звучать короткие импульсы. Проверьте комфортную громкость.", flush=True)
    report = {"utc": datetime.now(timezone.utc).isoformat(), "models": models, "passed": False,
              "emulators": [s.startswith("emulator-") for s in pair],
              "scope": "Передача и программный вывод. Акустическая задержка не измеряется."}
    opts.results.mkdir(parents=True, exist_ok=True)
    out = opts.results / (datetime.now().strftime("%Y%m%d-%H%M%S") + ".json")
    pool = ThreadPoolExecutor(max_workers=2)
    jobs = []
    installed = False
    try:
        for result in [pool.submit(install,d,opts.app,opts.tests) for d in pair]:
            result.result()
        installed = True
        print("Запускаю первый телефон…", flush=True)
        jobs.append(pool.submit(invoke,a,"host",interrupt_transfer=opts.interrupt_transfer))
        _, address, pin = wait_event(a,"LISTEN",jobs[0])
        address = opts.address or address
        if not ipaddress.IPv4Address(address).is_private or not re.fullmatch(r"[a-f0-9]{64}",pin):
            raise RuntimeError("Проверьте Wi-Fi. Укажите адрес первого телефона через --address.")
        print("Соединяю устройства…", flush=True)
        jobs.append(pool.submit(invoke,b,"listener",address,pin,opts.interrupt_transfer))
        codes = [wait_event(d,"VERIFY",j,companion=jobs[1-i])[1] for i,(d,j) in enumerate(zip(pair,jobs))]
        if codes[0] != codes[1] or not re.fullmatch(r"\d{6}",codes[0]):
            raise RuntimeError("Коды не совпали. Передача запрещена.")
        print("Коды совпали. Проверяю отмену, звук, паузу, перемотку, возврат и очистку кэша тестового трека…", flush=True)
        for d in pair:
            command("-s", d, "shell", "run-as", PACKAGE, "sh", "-c",
                    "'echo " + codes[0] + " > files/pair-approve'")
        while not all(job.done() for job in jobs):
            for job in jobs:
                if job.done() and "OK (1 test)" not in job.result():
                    raise RuntimeError("Ошибка Android-теста. " + job.result()[-1600:])
            time.sleep(.5)
        for job in jobs:
            if "OK (1 test)" not in job.result():
                raise RuntimeError("Ошибка Android-теста. " + job.result()[-1600:])
        data = [summary(events(d)) for d in pair]
        if opts.interrupt_transfer:
            parts = [row.get("PARTIAL", {}) for row in data]
            if ("RETRY_LIMIT" not in data[0] or parts[0] != parts[1] or
                    not 0 < parts[0].get("offset", 0) <= parts[0].get("total", 0)):
                raise RuntimeError("Не подтверждена докачка после трёх разрывов соединения.")
            if any(not row.get("TAIL", {}).get("signal") for row in data):
                raise RuntimeError("Нет сигнала после перемотки с конца записи.")
            for role, expected in (("GUEST", [0, 1]), ("HOST", [1, 0])):
                pauses = [row.get(f"OUTPUT_{role}_PAUSED", {}) for row in data]
                positions = [event.get("posNs", 0) for event in pauses]
                if (positions[0] <= 0 or positions[0] != positions[1] or
                        [event.get("injected") for event in pauses] != expected):
                    raise RuntimeError(f"Нет общей паузы после отказа аудиовыхода ({role}).")
                for row, pause in zip(data, pauses):
                    resumed = row.get(f"OUTPUT_{role}_RESUMED", {})
                    if (resumed.get("signal", 0) <= 100 or
                            resumed.get("pos", 0) <= pause.get("pos", 0)):
                        raise RuntimeError(f"Нет сигнала после повтора при отказе аудиовыхода ({role}).")
        if any("PASS" not in row or not row.get("HASH") for row in data) or data[0]["HASH"] != data[1]["HASH"]:
            raise RuntimeError("Недостаточно данных или разные контрольные суммы.")
        if "CANCELLED" not in data[0] or any(not row.get("REPLAY",{}).get("signal") for row in data):
            raise RuntimeError("Не подтверждена отмена или повторный запуск.")
        if any("CLEARED" not in row or "RECOVERED" not in row or
               not row.get("RELOADED", {}).get("signal") for row in data):
            raise RuntimeError("Не подтверждено восстановление после удаления тестовой копии.")
        for step in ("PAUSED", "RESTORED", "ENDED"):
            positions = [item.get(step, {}).get("pos") for item in data]
            if None in positions or positions[0] != positions[1]:
                raise RuntimeError(f"Разные позиции после {step} в мс — {positions}.")
        if data[1].get("SEEK", {}).get("pos") != 11000:
            raise RuntimeError("Второй телефон не перешёл на 11-ю секунду.")
        held = data[1].get("REUSED", {}).get("pos", 0)
        if held < 11000 or held != data[1].get("INTERRUPTED", {}).get("pos"):
            raise RuntimeError("До сверки с первым телефоном позиция второго изменилась.")
        report["passed"] = True
    finally:
        if installed:
            report["devices"] = [summary(events(d)) for d in pair]
            for d in pair:
                try:
                    command("-s", d, "shell", "am", "force-stop", PACKAGE)
                    cleanup_events(d)
                except (RuntimeError, OSError, subprocess.SubprocessError):
                    print("Не удалось удалить временные файлы теста. Переподключите устройство и удалите тестовые пакеты.", file=sys.stderr)
        pool.shutdown(wait=False, cancel_futures=True)
        out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n",encoding="utf-8")
        print("Отчёт —", out)
    print("Готово. Два устройства подтвердили один трек, аудиовывод и возврат после обрыва.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as error:
        print("Не удалось завершить проверку.", error, file=sys.stderr)
        sys.exit(1)
