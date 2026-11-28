const calendar = document.getElementById("date-picker");
const heading = calendar.querySelector("#calendar-heading");
const previous = calendar.querySelector("[data-calendar-prev]");
const next = calendar.querySelector("[data-calendar-next]");
const todayButton = calendar.querySelector("[data-calendar-today]");
const options = calendar.querySelector(".calendar-options");
const weekdays = calendar.querySelector(".calendar-weekdays");

const toDate = (year, month, day) => {
  const date = new Date(0);
  date.setUTCFullYear(year, month - 1, day);
  return date;
};

const readValue = (value) => {
  const parts = value.trim().match(/^(\d{4})(?:年|-)(\d{1,2})(?:(?:月|-)(\d{1,2}))?/);
  return parts && toDate(Number(parts[1]), Number(parts[2]), Number(parts[3] ?? 1));
};

const today = readValue(calendar.dataset.today);
let currentInput;
let trigger;
let selected;
let cursor;

function choose(date) {
  const kind = currentInput.dataset.dateKind;
  let value = `${date.getUTCFullYear()}年${date.getUTCMonth() + 1}月`;
  if (kind !== "month") {
    value += `${date.getUTCDate()}日`;
  }
  if (kind === "time") {
    const time = currentInput.value.match(/\d{2}:\d{2}(?::\d{2})?/);
    value += " " + (time ? time[0] : "00:00:00");
  }
  currentInput.value = value;
  currentInput.dispatchEvent(new Event("change", { bubbles: true }));
  calendar.close();
}

function appendOption(date, label, isSelected, isToday) {
  const button = document.createElement("button");
  const year = date.getUTCFullYear();
  const month = date.getUTCMonth() + 1;
  const day = date.getUTCDate();
  const fullLabel = `${year}年${month}月` + (currentInput.dataset.dateKind === "month" ? "" : `${day}日`);
  button.type = "button";
  button.className = isSelected ? "" : "quiet";
  button.textContent = label;
  button.setAttribute("aria-label", fullLabel);
  button.setAttribute("aria-pressed", String(isSelected));
  if (isToday) {
    button.setAttribute("aria-current", "date");
  }
  button.addEventListener("click", () => choose(date));
  options.append(button);
}

function render() {
  const year = cursor.getUTCFullYear();
  const month = cursor.getUTCMonth() + 1;
  const monthOnly = currentInput.dataset.dateKind === "month";
  heading.textContent = monthOnly ? `${year}年` : `${year}年${month}月`;
  previous.textContent = monthOnly ? "上一年" : "上一月";
  next.textContent = monthOnly ? "下一年" : "下一月";
  previous.disabled = year === 1900 && (monthOnly || month === 1);
  next.disabled = year === 9999 && (monthOnly || month === 12);
  weekdays.hidden = monthOnly;
  todayButton.textContent = monthOnly ? "本月" : "今天";
  options.replaceChildren();
  options.classList.toggle("months", monthOnly);

  if (monthOnly) {
    for (let item = 1; item <= 12; item += 1) {
      const date = toDate(year, item, 1);
      const sameMonth = (other) => other?.getUTCFullYear() === year && other.getUTCMonth() + 1 === item;
      appendOption(date, `${item}月`, sameMonth(selected), sameMonth(today));
    }
    return;
  }

  const leading = (cursor.getUTCDay() + 6) % 7;
  for (let index = 0; index < leading; index += 1) {
    options.append(document.createElement("span"));
  }
  const last = toDate(year, month + 1, 0).getUTCDate();
  for (let day = 1; day <= last; day += 1) {
    const date = toDate(year, month, day);
    appendOption(date, String(day), selected?.getTime() === date.getTime(), today.getTime() === date.getTime());
  }
}

function move(step) {
  const year = cursor.getUTCFullYear();
  const month = cursor.getUTCMonth() + 1;
  cursor = currentInput.dataset.dateKind === "month" ? toDate(year + step, month, 1) : toDate(year, month + step, 1);
  render();
}

previous.addEventListener("click", () => move(-1));
next.addEventListener("click", () => move(1));
todayButton.addEventListener("click", () => choose(today));
calendar.querySelector("[data-calendar-close]").addEventListener("click", () => calendar.close());
calendar.addEventListener("close", () => trigger.focus());

for (const button of document.querySelectorAll("[data-calendar-open]")) {
  button.hidden = false;
  button.addEventListener("click", () => {
    trigger = button;
    currentInput = button.parentElement.querySelector("[data-date-kind]");
    selected = readValue(currentInput.value);
    const origin = selected?.getUTCFullYear() >= 1900 ? selected : today;
    cursor = toDate(origin.getUTCFullYear(), origin.getUTCMonth() + 1, 1);
    render();
    calendar.showModal();
    (options.querySelector('[aria-pressed="true"]') ?? options.querySelector("button")).focus();
  });
}
