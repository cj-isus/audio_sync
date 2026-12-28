// Input and output values are the slider positions shown on each phone.
function suggestedTrims(measurement, first, second) {
  "use strict";
  const valid = value => Number.isInteger(value) && Math.abs(value) <= 250;
  if (!valid(first) || !valid(second)) {
    throw new Error("Введите два целых числа от −250 до +250.");
  }
  const delta = measurement.right_minus_left_ms;
  const noise = measurement.median_deviation_ms;
  if (Math.abs(delta) <= Math.max(2, 2 * noise)) {
    return { kind: "small", first, second };
  }
  // With an even number of pulses the median can be a half millisecond.
  // Match Python's round-to-even before choosing whole slider steps.
  const amount = Math.abs(delta);
  const low = Math.floor(amount);
  const rounded = amount - low === .5 && low % 2 === 0 ? low : Math.round(amount);
  const early = delta > 0 ? first : second;
  const late = delta > 0 ? second : first;
  const room = 500 - early + late;
  if (amount > room + .5) return { kind: "limit" };
  // A tie at the limit can still be resolved within half a millisecond.
  const correction = Math.min(rounded, room);
  let add = correction <= 250 ? correction : Math.floor(correction / 2);
  // Respect both limits, including a previous adjustment in either direction.
  add = Math.max(correction - (late + 250), Math.min(250 - early, add));
  const result = [early + add, late - (correction - add)];
  if (delta < 0) result.reverse();
  return { kind: "adjust", first: result[0], second: result[1] };
}

function installCalibration() {
  "use strict";
  const get = id => document.getElementById(id);
  const number = value => String(value).replace(".", ",").replace("-", "−");
  const sign = value => (value > 0 ? "+" : "") + number(value);
  const unit = ms => sign(ms) + " мс";
  const choose = get("audioFile");
  const origin = get("origin");
  const inputs = [get("trimL"), get("trimR")];
  const status = get("status");
  const error = get("error");
  const demo = get("demo");
  const results = get("result");
  let measurement = null;
  let example = 0;
  let activeRead = 0;
  let downloadUrl = "";

  function svg(name, attributes) {
    const node = document.createElementNS("http://www.w3.org/2000/svg", name);
    for (const key of Object.keys(attributes)) node.setAttribute(key, attributes[key]);
    return node;
  }

  function waves(delay) {
    const shift = delay == null ? 43 : Math.sign(delay) * Math.min(93, Math.sqrt(Math.abs(delay)) * 8);
    ["waveL", "waveR"].forEach((id, side) => {
      const wave = get(id);
      wave.textContent = "";
      wave.setAttribute("transform", "translate(" + (176 + (side ? shift : -shift)) + " 36)");
      const envelope = [2, 4, 7, 4, 10, 5, 11, 20, 32, 18, 30, 14, 8, 12, 6, 8, 4, 3, 1];
      if (side) envelope.reverse();
      envelope.forEach((value, i) => {
        wave.appendChild(svg("path", { d: "M" + (i - 9) * 5.5 + " " + (-value) + "V" + value }));
      });
    });
  }

  function showPairs(pairs) {
    const rows = get("rows");
    const graph = get("graph");
    rows.textContent = "";
    graph.textContent = "";
    const deltas = pairs.map(p => p.right - p.left);
    const middle = measurement.right_minus_left_ms;
    const spread = Math.max(5, ...deltas.map(v => Math.abs(v - middle)));
    const drawing = svg("svg", { viewBox: "0 0 360 132" });
    const text = (value, x, y) => {
      const node = svg("text", { x, y, fill: "currentColor", "font-size": 13 });
      node.textContent = value;
      drawing.appendChild(node);
    };
    [1, 0, -1].forEach(side => {
      const y = 55 - 37 * side;
      drawing.appendChild(svg("line", { x1: 72, x2: 344, y1: y, y2: y, stroke: side ? "#365159" : "#87e2cd", "stroke-dasharray": side ? "3 5" : "2 4" }));
      text(sign(middle + side * spread), 10, y + 4);
    });
    text("мс", 10, 120);
    text("Номер импульса", 146, 120);
    pairs.forEach((pair, i) => {
      const x = 77 + i * 262 / (pairs.length - 1);
      const y = 55 - (deltas[i] - middle) * 37 / spread;
      const outlier = Math.abs(deltas[i] - middle) > 15;
      drawing.appendChild(svg("circle", { cx: x, cy: y, r: 3.2, fill: outlier ? "#ffc17e" : "#87e2cd" }));
      if (i === 0 || i === pairs.length - 1) text(i + 1, x - 5, 120);
      const row = rows.insertRow();
      const label = document.createElement("th");
      label.scope = "row";
      label.textContent = i + 1;
      row.appendChild(label);
      for (const value of [pair.left, pair.right, sign(deltas[i])]) row.insertCell().textContent = value;
    });
    graph.appendChild(drawing);
  }

  function updateAdvice(announce) {
    const message = get("validation");
    message.textContent = "";
    const trims = inputs.map(el => el.valueAsNumber);
    let next;
    try {
      next = suggestedTrims(measurement, ...trims);
    } catch (problem) {
      get("answer").hidden = true;
      inputs.forEach((el, i) => el.setAttribute("aria-invalid", String(!Number.isInteger(trims[i]) || Math.abs(trims[i]) > 250)));
      message.textContent = problem.message;
      get("settings").open = true;
      const firstInvalid = inputs.find(el => el.getAttribute("aria-invalid") === "true");
      if (firstInvalid) firstInvalid.focus();
      return;
    }
    inputs.forEach(el => el.removeAttribute("aria-invalid"));
    const limit = next.kind === "limit";
    const small = next.kind === "small";
    const basis = get("basis");
    basis.hidden = small;
    basis.textContent = trims.some(value => value !== 0) ?
      "Сдвиги при записи на первом и втором телефонах — " + unit(trims[0]) + " и " + unit(trims[1]) + "." :
      "Расчёт для двух нулевых сдвигов. Если сдвиг уже был задан, откройте «Сдвиг уже меняли?», укажите оба значения и нажмите «Пересчитать».";
    get("answer").hidden = false;
    get("values").hidden = limit || small;
    get("adjust").textContent = limit ? "Не хватает диапазона" :
      small ? "Оставьте текущие сдвиги" : "Выставьте в плеерах";
    const tip = get("tip");
    if (limit) {
      tip.textContent = "Проверьте, как выбраны каналы. Сбросьте сдвиги на обоих телефонах, отключите Bluetooth и сделайте новую запись.";
    } else if (small) {
      tip.textContent = "Разница мала для этой записи. Проверьте на слух, что каждый телефон играет только свой канал.";
    } else {
      get("outL").textContent = unit(next.first);
      get("outR").textContent = unit(next.second);
      tip.textContent = "Задайте эти значения в разделе «Настроить звук» и запишите ещё один проход с ними.";
    }
    if (announce) {
      get("settings").open = false;
      get("adjust").focus();
      status.textContent = limit || small ? get("adjust").textContent :
        "Для первого телефона " + unit(next.first) + ", для второго " + unit(next.second) + ".";
    }
  }

  function present(parsed, source, demoDelay) {
    if (parsed.original) {
      throw new Error("Это исходный тестовый файл. Запишите его воспроизведение на обоих телефонах с помощью отдельного диктофона. Выберите полученную запись.");
    }
    measurement = PairMeasure.estimate(parsed.samples, parsed.rate);
    example = demoDelay;
    const delta = measurement.right_minus_left_ms;
    const measured = Math.abs(delta);
    get("selection").hidden = true;
    demo.hidden = true;
    get("benchHeading").textContent = example ? "Пример расчёта" : "Результат измерения";
    origin.textContent = example ? "Искусственный сигнал · 16 секунд" : source;
    get("reverse").hidden = !example;
    get("reset").textContent = example ? "Проверить свою запись" : "Новая запись";
    get("finding").textContent = measured === 0 ? "Маркеры совпали" :
      (delta > 0 ? "Левый" : "Правый") + " раньше на " + number(measured) + " мс";
    get("summary").textContent = "Пар импульсов — " + measurement.pulses +
      ". Медианное отклонение — " + number(measurement.median_deviation_ms) + " мс.";
    get("trace").open = false;
    get("settings").open = false;
    inputs.forEach(el => { el.value = "0"; });
    waves(delta);
    showPairs(measurement.pairs);
    updateAdvice(false);
    status.textContent = "";
    results.hidden = false;
    get("finding").focus();
  }

  function reset() {
    activeRead++;
    example = 0;
    measurement = null;
    get("selection").hidden = false;
    get("benchHeading").textContent = "Запись с диктофона";
    results.hidden = true;
    error.textContent = "";
    status.textContent = "";
    origin.textContent = "";
    get("rows").textContent = "";
    get("graph").textContent = "";
    choose.value = "";
    choose.disabled = false;
    demo.hidden = false;
    demo.disabled = false;
    waves();
    choose.focus();
  }

  function analyze(file, demoDelay) {
    const ticket = ++activeRead;
    error.textContent = "";
    status.textContent = "Проверяем импульсы…";
    choose.disabled = true;
    demo.disabled = true;
    function failure(problem) {
      if (ticket !== activeRead) return;
      reset();
      error.textContent = problem.message || "Не получилось прочитать WAV. Проверьте формат и попробуйте ещё раз.";
    }
    function finish(buffer) {
      if (ticket !== activeRead) return;
      try {
        present(PairMeasure.read(buffer), file ? file.name : "", demoDelay);
      } catch (problem) {
        failure(problem);
      }
    }
    if (demoDelay) {
      try { finish(PairMeasure.generate(demoDelay)); } catch (problem) { failure(problem); }
      return;
    }
    if (file.size > 12 * 1024 * 1024) {
      failure(new Error("Размер больше 12 МиБ. Оставьте в файле один проход длительностью 16 секунд."));
      return;
    }
    const reader = new FileReader();
    reader.onload = () => finish(reader.result);
    reader.onerror = reader.onabort = () => failure(new Error("Не получилось прочитать файл. Выберите запись из памяти устройства."));
    try { reader.readAsArrayBuffer(file); } catch (problem) { failure(problem); }
  }

  function prepareFile() {
    if (downloadUrl) return;
    const wav = new Blob([PairMeasure.generate()], { type: "audio/wav" });
    downloadUrl = URL.createObjectURL(wav);
    get("download").href = downloadUrl;
    get("download").hidden = false;
  }
  try {
    prepareFile();
    waves();
  } catch (problem) {
    error.textContent = "Не удалось запустить измеритель. Откройте страницу в другом браузере или воспользуйтесь комплектом для компьютера.";
    choose.disabled = true;
    return;
  }
  window.addEventListener("pagehide", event => {
    if (!event.persisted && downloadUrl) {
      URL.revokeObjectURL(downloadUrl);
      downloadUrl = "";
    }
  });
  window.addEventListener("pageshow", prepareFile);
  choose.addEventListener("change", () => {
    const file = choose.files[0];
    if (file) analyze(file, 0);
  });
  demo.hidden = false;
  demo.addEventListener("click", () => analyze(null, 23));
  get("reverse").addEventListener("click", () => analyze(null, -example));
  get("reset").addEventListener("click", reset);
  inputs.forEach(input => input.addEventListener("input", () => {
    get("answer").hidden = true;
    status.textContent = "";
    get("validation").textContent = "";
    input.removeAttribute("aria-invalid");
  }));
  get("recalculate").addEventListener("click", () => updateAdvice(true));
}

if (typeof module !== "undefined" && module.exports) module.exports = suggestedTrims;
if (typeof document !== "undefined") installCalibration();
