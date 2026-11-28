function cents(value) {
  const parts = value.trim().match(/^([0-9]{1,6})(?:\.([0-9]{1,2}))?$/);
  return parts ? Number(parts[1]) * 100 + Number((parts[2] ?? "").padEnd(2, "0")) : 0;
}

function yuan(value) {
  return "¥" + (value / 100).toFixed(2);
}

for (const draft of document.querySelectorAll("[data-entry-draft]")) {
  const kind = draft.querySelector('[name="kind"]');
  const mode = draft.querySelector('[name="splitMode"]');
  const amount = draft.querySelector('[name="amount"]');
  const controls = draft.querySelector("[data-split-controls]");
  const noSplit = draft.querySelector("[data-no-split]");
  const totals = draft.querySelector("[data-split-totals]");
  const totalOutput = draft.querySelector("[data-split-total]");
  const surplusOutput = draft.querySelector("[data-split-surplus]");
  const members = Array.from(draft.querySelectorAll("[data-split-member]")).map((row) => ({
    selected: row.querySelector('[name="members"]'),
    specified: row.querySelector("[data-specified]"),
    share: row.querySelector("[data-equal-share]")
  }));

  function render() {
    const needsSplit = kind.value === "EXPENSE";
    const equal = mode.value === "EQUAL";
    const value = cents(amount.value);
    const count = members.filter((member) => member.selected.checked).length;
    const ready = needsSplit && equal && value > 0 && count > 0;
    const share = ready ? Math.ceil(value / count) : 0;
    controls.hidden = !needsSplit;
    noSplit.hidden = needsSplit;
    totals.hidden = !ready;
    for (const member of members) {
      member.specified.hidden = equal;
      member.share.hidden = !ready || !member.selected.checked;
      member.share.value = member.share.hidden ? "" : yuan(share);
    }
    totalOutput.textContent = yuan(share * count);
    surplusOutput.textContent = yuan(share * count - (ready ? value : 0));
  }

  draft.addEventListener("input", render);
  draft.addEventListener("change", render);
  render();
}
