"use strict";

const $ = (id) => document.getElementById(id);
const number = new Intl.NumberFormat("ru-RU");
const chips = (value) => number.format(value);
const streets = { PREFLOP: "Префлоп", FLOP: "Флоп", TURN: "Тёрн", RIVER: "Ривер", SHOWDOWN: "Вскрытие", COMPLETE: "Раздача завершена" };
const categories = { HIGH_CARD: "Старшая карта", ONE_PAIR: "Пара", TWO_PAIR: "Две пары", THREE_OF_A_KIND: "Тройка", STRAIGHT: "Стрит", FLUSH: "Флеш", FULL_HOUSE: "Фулл-хаус", FOUR_OF_A_KIND: "Каре", STRAIGHT_FLUSH: "Стрит-флеш" };
const actionNames = { FOLD: "Фолд", CHECK: "Чек", CALL: "Колл", BET: "Бет", RAISE: "Рейз" };
const suits = { s: "♠", h: "♥", d: "♦", c: "♣" };
const bots = {
    "heuristic-v1": ["Эвристический", "Чередует коллы, ставки и рейзы.", "M12 3v18M6 21h12M3 7l18-2M6 7l-4 8h8L6 7m12-2-4 8h8l-4-8"],
    "calling-v1": ["Пассивный", "Всегда выбирает чек или колл.", "M3 9h15l-4-4M21 15H6l4 4"],
    "tight-v1": ["Тайтовый", "Редко играет со слабой рукой.", "M12 2 3 6v5q1 7 9 11 8-4 9-11V6Z"],
    "aggressive-v1": ["Агрессивный", "Часто ставит и повышает по минимуму.", "M14 2 4 14h7l-1 8 10-12h-7Z"],
    "random-v1": ["Случайный", "Выбирает ход и размер ставки наугад.", "M3 6h2q4 0 7 6t7 6h2m-3-3 3 3-3 3M3 18h2q2 0 4-2m6-8q2-2 4-2h2m-3-3 3 3-3 3"]
};
let state = null;
let busy = false;
let range = null;
let renderedHistory = "";
let renderedBoard = "";
let replayData = null;
let replayIndex = 0;
let pendingResume = null;
let loadingReplay = null;

function cancelResume() {
    pendingResume = null;
    $("resume-dialog").close();
}

function tableState() {
    if (!replayData) return state;
    const step = replayData.steps[replayIndex];
    const history = replayData.events.slice(0, step.prefixEnd).filter(event => event.type !== "deal_hidden");
    return { ...step.state, history, matchSettings: replayData.matchSettings };
}

function nextBettingLevel(level, event) {
    if (event.type === "deal_board") return 0;
    if (event.type !== "action") return level;
    if (event.action === "BET") return 1;
    return event.action === "RAISE" ? level + 1 : level;
}

function actionName(type, level) {
    return type === "RAISE" && level === 3 ? "3-бет" : actionNames[type];
}

function element(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
}

function chipStacks(amount) {
    const stacks = element("span", "chip-stacks");
    stacks.setAttribute("aria-hidden", "true");
    if (!Number.isSafeInteger(amount) || amount <= 0) return stacks;
    let remaining = amount;
    for (const denomination of [5000, 1000, 500, 100, 25, 5, 1]) {
        const count = Math.floor(remaining / denomination);
        remaining %= denomination;
        if (!count) continue;
        const column = element("span", `chip-column chip-${denomination}`);
        // Bound the illustration's size; the adjacent amount always shows the exact total.
        for (let index = 0; index < Math.min(count, 5); index++) {
            column.append(element("span", "poker-chip"));
        }
        stacks.append(column);
        if (stacks.children.length === 3) break;
    }
    return stacks;
}

function renderSeatNote(id, amount, text, label) {
    const note = $(id);
    const showChips = amount > 0 && !tableState().complete;
    note.classList.toggle("has-wager", showChips);
    if (showChips) {
        note.replaceChildren(chipStacks(amount), element("strong", "bet-amount", chips(amount)));
        note.setAttribute("aria-label", `${label}: ${chips(amount)} фишек`);
    } else {
        note.textContent = text;
        note.removeAttribute("aria-label");
    }
}

function historyAvatar(isHuman) {
    const avatar = element("span", `event-avatar ${isHuman ? "you" : "bot"}`);
    avatar.setAttribute("aria-hidden", "true");
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("focusable", "false");
    const shapes = isHuman
        ? [["circle", { cx: 12, cy: 8, r: 3.5 }], ["path", { d: "M5 21v-2a7 7 0 0 1 14 0v2" }]]
        : [["rect", { x: 5, y: 6, width: 14, height: 14, rx: 3 }], ["path", { d: "M12 3v3M2 11v4m20-4v4M9 16h6M9 10v1m6-1v1" }]];
    for (const [tag, attributes] of shapes) {
        const shape = document.createElementNS("http://www.w3.org/2000/svg", tag);
        for (const [key, value] of Object.entries(attributes)) shape.setAttribute(key, String(value));
        svg.append(shape);
    }
    avatar.append(svg);
    return avatar;
}

function card(code, hidden = false) {
    const node = element("div", "card");
    if (hidden) {
        node.classList.add("back");
        node.setAttribute("aria-label", "Закрытая карта");
        return node;
    }
    if (!code) {
        node.classList.add("placeholder");
        node.textContent = "♠";
        node.setAttribute("aria-label", "Карта ещё не сдана");
        return node;
    }
    const rank = code[0] === "T" ? "10" : code[0];
    const suit = suits[code[1]];
    if (code[1] === "h" || code[1] === "d") node.classList.add("red");
    node.setAttribute("aria-label", `${rank} ${suit}`);
    node.append(element("span", "card-rank", rank), element("span", "card-small-suit", suit), element("span", "card-suit", suit));
    return node;
}

function labelButton(id, title, subtitle) {
    $(id).replaceChildren(document.createTextNode(title), element("span", "", subtitle));
}

function wagerValue() {
    return Number($("wager").value);
}

function validWager() {
    const value = wagerValue();
    return range && Number.isSafeInteger(value) && value >= range.min && value <= range.max;
}

function updateWager(value) {
    $("wager").value = String(value);
    $("wager-slider").value = String(value);
    updateRaiseButton();
}

function updateRaiseButton() {
    const view = tableState();
    const type = view?.legal.bet.min ? "BET" : "RAISE";
    // The big blind is the first wager preflop; each new board street starts at zero.
    const title = view?.legal.raise.min
        ? actionName(type, view.history.reduce(nextBettingLevel, 1) + 1) : actionNames[type];
    labelButton("raise-button", title, range ? `До ${chips(wagerValue() || range.min)}` : "Недоступен");
    $("raise-button").disabled = busy || Boolean(replayData) || !state || !validWager();
    $("wager").setAttribute("aria-invalid", String(Boolean(range && !validWager())));
    $("wager-chips").replaceChildren(...chipStacks(wagerValue()).children);
}

function lockControls() {
    const ready = state && !busy && !replayData;
    $("reset-button").disabled = !ready;
    $("next-button").disabled = !ready;
    $("fold-button").disabled = !ready || !state.legal.fold;
    $("call-button").disabled = !ready || !(state.legal.check || state.legal.callAmount > 0);
    $("wager").disabled = !ready || !range;
    $("wager-slider").disabled = !ready || !range || range.min === range.max;
    document.querySelectorAll("[data-preset]").forEach((button) => { button.disabled = !ready || !range; });
    $("table-stage").setAttribute("aria-busy", String(busy));
    updateRaiseButton();
    $("replay-open").disabled = !state || busy;
    $("hand-select").disabled = !state || busy;
    $("replay-exit").disabled = !state || (busy && !loadingReplay);
    $("replay-slider").disabled = !state || busy;
    $("replay-prev").disabled = !state || busy || replayIndex === 0;
    $("replay-next").disabled = !state || busy || !replayData || replayIndex === replayData.steps.length - 1;
    $("resume-button").disabled = busy || !state || !replayData?.steps[replayIndex].canResume;
}

function render() {
    const s = tableState();
    const id = s.matchSettings.agentId;
    $("bot-name").textContent = id ? `${bots[id][0]} · ${id.split("-").pop()}` : "Бот";
    range = s.legal.bet.min ? s.legal.bet : s.legal.raise.min ? s.legal.raise : null;
    $("blinds").textContent = `${chips(s.smallBlind)} / ${chips(s.bigBlind)}`;
    $("human-stack").textContent = chips(s.stacks[0]);
    $("bot-stack").textContent = chips(s.stacks[1]);
    $("human-dealer").hidden = s.buttonSeat !== 0;
    $("bot-dealer").hidden = s.buttonSeat !== 1;
    $("human-cards").replaceChildren(...(s.holeCards.length ? s.holeCards.map((code) => card(code)) : [card(null, true), card(null, true)]));
    $("bot-cards").replaceChildren(...(s.opponentCards.length ? s.opponentCards.map((code) => card(code)) : [card(null, true), card(null, true)]));
    const boardKey = `${s.handNumber}:${s.version}:${s.board.join(",")}`;
    if (renderedBoard !== boardKey) {
        // Keep existing board cards in place when only the betting has changed.
        const previous = $("board").dataset.cards;
        if (previous !== s.board.join(",") || $("board").children.length !== 5) {
            $("board").replaceChildren(...Array.from({ length: 5 }, (_, i) => card(s.board[i])));
            $("board").dataset.cards = s.board.join(",");
        }
        renderedBoard = boardKey;
    }
    $("pot").textContent = chips(s.complete ? s.result.pot : s.pot);
    $("pot-chips").replaceChildren(...chipStacks(s.complete ? s.result.pot : s.pot).children);
    $("pot-label").textContent = s.complete ? "РАЗЫГРАННЫЙ БАНК" : "ОБЩИЙ БАНК";
    $("street").textContent = streets[s.street];
    $("hand-label").textContent = `РАЗДАЧА № ${s.handNumber}`;
    $("human-seat").classList.toggle("complete", s.complete);
    $("human-tag").textContent = s.complete ? "ИГРОК" : "ВАШ ХОД";
    renderSeatNote("human-note", s.streetBets[0], s.complete ? (s.result.categories[0] ? categories[s.result.categories[0]] : "Раздача завершена") : "Ваш ход", "Ваша ставка");
    renderSeatNote("bot-note", s.streetBets[1], s.complete ? (s.result.categories[1] ? categories[s.result.categories[1]] : "Карты не раскрыты") : "Ждёт вашего решения", "Ставка бота");
    $("status").textContent = s.complete ? (s.matchOver ? "Матч завершён" : "Хорошая раздача. Продолжим?") : "Ваш ход";
    $("decision-hint").textContent = s.complete ? "Игра на условные фишки" : (s.legal.callAmount ? `Для колла: ${chips(s.legal.callAmount)}` : "Можно сделать чек");
    $("action-controls").hidden = s.complete || Boolean(replayData);
    $("hand-result").hidden = !s.complete || Boolean(replayData);
    $("replay-controls").hidden = !replayData;
    if (range) {
        for (const id of ["wager", "wager-slider"]) {
            $(id).min = String(range.min);
            $(id).max = String(range.max);
        }
        updateWager(range.min);
        $("wager-limits").textContent = `${chips(range.min)} — ${chips(range.max)}`;
    } else {
        $("wager").value = "";
        $("wager-slider").value = "0";
        $("wager-limits").textContent = s.complete ? "" : "Повышение недоступно";
    }
    labelButton("call-button", s.legal.check ? "Чек" : "Колл", s.legal.check ? "Без ставки" : chips(s.legal.callAmount));
    if (s.complete && !replayData) renderResult();
    if (replayData) renderReplay(s.history);
    renderHandSelect();
    renderHistory(s);
    lockControls();
}

function renderHandSelect() {
    const select = $("hand-select");
    const key = JSON.stringify(state.hands);
    if (select.dataset.hands === key) return;
    const selected = replayData ? replayData.handNumber : state.handNumber;
    select.replaceChildren(...state.hands.map((hand) => {
        const option = element("option", "", `№ ${hand.handNumber} · ${hand.complete ? "Завершена" : "В игре"}`);
        option.value = String(hand.handNumber);
        return option;
    }));
    select.value = String(selected);
    select.dataset.hands = key;
}

function replayEventText(event, history) {
    const player = event.seat === 0 ? "Вы" : "Бот";
    switch (event.type) {
        case "post_blind": return `${player}: блайнд ${chips(event.amount)}`;
        case "deal_hole": return "Сданы ваши закрытые карты";
        case "deal_hidden": return "Сданы закрытые карты бота";
        case "action": return `${player}: ${actionName(event.action, history.reduce(nextBettingLevel, 1))}${event.to ? ` до ${chips(event.to)}` : ""}`;
        case "deal_board": return `Сданы общие карты · ${streets[event.street]}`;
        case "return_uncalled": return `${player}: возврат ${chips(event.amount)}`;
        case "showdown": return `${player}: ${categories[event.category]}`;
        case "payout": return `${player}: выплата ${chips(event.amount)}`;
        default: return "Начало раздачи · до постановки блайндов";
    }
}

function renderReplay(history) {
    const step = replayData.steps[replayIndex];
    $("replay-title").textContent = `Раздача № ${replayData.handNumber}`;
    $("replay-slider").max = String(replayData.steps.length - 1);
    $("replay-slider").value = String(replayIndex);
    $("replay-progress").textContent = `${replayIndex} / ${replayData.steps.length - 1}`;
    $("replay-event").textContent = replayEventText(replayData.events[step.prefixEnd - 1] ?? {}, history);
    $("status").textContent = "Просмотр истории";
    $("decision-hint").textContent = step.state.decisionPoint ? (step.state.actingSeat === 0 ? "Точка вашего решения" : "Точка решения бота") : "Событие раздачи";
    $("human-tag").textContent = step.canResume ? "ВАШЕ РЕШЕНИЕ" : "ИГРОК";
    $("replay-hint").textContent = step.canResume ? "Можно вернуться к этому ходу и выбрать другое действие."
        : step.state.complete ? (replayData.outcomeVerified ? "Результат проверен по истории раздачи." : "Для проверки результата недостаточно известных карт.")
        : "Продолжить игру можно в точке своего решения.";
    if (!step.state.complete) {
        if (!step.state.streetBets[0]) $("human-note").textContent = step.canResume ? "Ваше решение" : "Просмотр истории";
        if (!step.state.streetBets[1]) $("bot-note").textContent = "Просмотр истории";
    }
}

function moveReplay(index) {
    if (!replayData || busy) return;
    cancelResume();
    replayIndex = Math.max(0, Math.min(index, replayData.steps.length - 1));
    render();
}

function renderResult() {
    const result = state.result;
    const won = result.winnerSeat === 0;
    $("result-title").textContent = result.winnerSeat === -1 ? "Банк поделён поровну" : won ? "Вы забираете банк!" : "Банк забирает бот";
    const net = result.net;
    const netText = `Ваш итог: ${net > 0 ? "+" : ""}${chips(net)} фишек`;
    $("result-detail").textContent = `${result.showdown ? "Вскрытие" : "Соперник сбросил карты"}. ${netText}.`;
    if (!result.showdown && !won) $("result-detail").textContent = `Вы сбросили карты. ${netText}.`;
    if (state.matchOver) {
        $("result-title").textContent = state.stacks[0] > 0 ? "Матч за вами!" : "Этот матч за ботом";
        $("result-detail").textContent = `${netText}. Можно настроить новый матч.`;
    }
    $("next-button").textContent = state.matchOver ? "Сыграть ещё раз ↻" : "Следующая раздача →";
}

function renderHistory(view) {
    const key = `${Boolean(replayData)}:${view.handNumber}:${JSON.stringify(view.history)}`;
    if (key === renderedHistory) return;
    renderedHistory = key;
    const list = $("history-list");
    const nearBottom = list.scrollTop + list.clientHeight >= list.scrollHeight - 45;
    const newHand = list.dataset.hand !== String(view.handNumber);
    const fragment = document.createDocumentFragment();
    fragment.append(element("li", "history-street", "Префлоп"));
    let level = 1;
    for (const event of view.history) {
        level = nextBettingLevel(level, event);
        if (event.type === "deal_board") {
            fragment.append(element("li", "history-street", streets[event.street]));
            const row = element("li", "history-row");
            row.append(element("span", "event-avatar", "♠"), element("span", "event-description", event.cards.map((code) => `${code[0] === "T" ? "10" : code[0]}${suits[code[1]]}`).join("  ")));
            fragment.append(row);
            continue;
        }
        if (event.type === "deal_hole") {
            if (replayData) fragment.append(element("li", "history-row", "Сданы ваши закрытые карты"));
            continue;
        }
        const row = element("li", "history-row");
        const isHuman = event.seat === 0;
        const avatar = historyAvatar(isHuman);
        const content = element("div");
        content.append(element("div", "event-name", isHuman ? "Вы" : "Бот"));
        let description = "";
        let amount = "";
        switch (event.type) {
            case "post_blind": description = event.seat === view.buttonSeat ? "Малый блайнд" : "Большой блайнд"; amount = chips(event.amount); break;
            case "action": description = actionName(event.action, level); amount = event.to ? `до ${chips(event.to)}` : ""; break;
            case "showdown": description = `Вскрытие · ${categories[event.category]}`; break;
            case "return_uncalled": description = "Возврат ставки"; amount = `+${chips(event.amount)}`; break;
            case "payout": description = "Забирает банк"; amount = `+${chips(event.amount)}`; break;
        }
        content.append(element("div", "event-description", description));
        row.append(avatar, content, element("span", "event-amount", amount));
        fragment.append(row);
    }
    list.replaceChildren(fragment);
    list.dataset.hand = String(view.handNumber);
    $("history-count").textContent = view.history.filter((event) => event.type === "action").length;
    if (nearBottom || newHand) list.scrollTop = list.scrollHeight;
}

async function request(command, fields = {}) {
    if (busy || (replayData && !["resume", "state", "replay"].includes(command))) return;
    cancelResume();
    busy = true;
    $("error").hidden = true;
    $("retry-button").hidden = true;
    const controller = new AbortController();
    if (command === "replay") loadingReplay = controller;
    lockControls();
    const timer = setTimeout(() => controller.abort(), 10000);
    try {
        const options = { signal: controller.signal, credentials: "same-origin" };
        if (command !== "state" && command !== "replay") {
            options.method = "POST";
            const { matchId, handId, version } = command === "resume" ? fields : state;
            options.body = new URLSearchParams({ ...fields, matchId, handId, version: String(version) });
        }
        const query = command === "replay" ? `?${new URLSearchParams({ ...fields, matchId: state.matchId })}` : "";
        const response = await fetch(`/api/${command}${query}`, options);
        const payload = await response.json();
        if (command === "replay" && controller !== loadingReplay) return;
        if (!response.ok) {
            if (response.status === 409) {
                $("resume-dialog").close();
                $("reset-dialog").close();
                state = replayData = range = null;
                const latest = await fetch("/api/state", { signal: controller.signal, credentials: "same-origin" });
                if (latest.ok) { state = await latest.json(); render(); }
            }
            if (response.status >= 500) state = replayData = range = null;
            throw new Error(payload.error || "Не удалось выполнить действие.");
        }
        if (command === "replay") {
            replayData = payload;
            replayIndex = 0;
        } else {
            state = payload;
            replayData = null;
        }
        render();
    } catch (error) {
        if (command === "replay" && controller !== loadingReplay) return;
        $("error").textContent = error instanceof TypeError || error.name === "AbortError" ? "Нет связи со столом. Проверьте, что сервер запущен, и переподключитесь." : error.message;
        $("error").hidden = false;
        $("retry-button").hidden = false;
        // A timed-out command may have reached the server. Read its state before allowing another.
        if (error instanceof TypeError || error instanceof SyntaxError || error.name === "AbortError") {
            state = null;
            replayData = null;
            range = null;
            $("status").textContent = "Связь со столом потеряна";
        }
    } finally {
        clearTimeout(timer);
        if (command !== "replay" || loadingReplay === controller) {
            loadingReplay = null;
            busy = false;
            lockControls();
        }
    }
}

$("fold-button").addEventListener("click", () => request("action", { type: "FOLD" }));
$("call-button").addEventListener("click", () => request("action", { type: state.legal.check ? "CHECK" : "CALL" }));
$("raise-button").addEventListener("click", () => { if (validWager()) request("action", { type: state.legal.bet.min ? "BET" : "RAISE", to: String(wagerValue()) }); });
$("next-button").addEventListener("click", () => state.matchOver ? openMatchForm() : request("next"));
$("retry-button").addEventListener("click", () => request("state"));
$("replay-open").addEventListener("click", () => request("replay", { hand: $("hand-select").value }));
$("replay-exit").addEventListener("click", () => {
    cancelResume();
    if (!replayData || !state) return;
    if (loadingReplay) {
        loadingReplay.abort();
        loadingReplay = null;
        busy = false;
    }
    const refresh = replayData.version !== state.version;
    replayData = null;
    if (refresh) {
        state = range = null;
        request("state");
    } else render();
});
$("replay-prev").addEventListener("click", () => moveReplay(replayIndex - 1));
$("replay-next").addEventListener("click", () => moveReplay(replayIndex + 1));
$("replay-slider").addEventListener("input", () => moveReplay(Number($("replay-slider").value)));
$("resume-button").addEventListener("click", () => {
    if (!replayData?.steps[replayIndex].canResume || busy) return;
    const { matchId, handId, version, handNumber } = replayData;
    pendingResume = { matchId, handId, version, hand: handNumber, step: replayIndex };
    $("resume-dialog").showModal();
});
$("resume-cancel").addEventListener("click", cancelResume);
$("resume-confirm").addEventListener("click", () => {
    if (pendingResume && $("resume-dialog").open) request("resume", pendingResume);
});
$("wager").addEventListener("input", () => { $("wager-slider").value = $("wager").value; updateRaiseButton(); });
$("wager-slider").addEventListener("input", () => updateWager(Number($("wager-slider").value)));
document.querySelectorAll("[data-preset]").forEach((button) => {
    button.addEventListener("click", () => {
        if (!range) return;
        const base = Math.max(...state.streetBets);
        const afterCallPot = state.pot + state.legal.callAmount;
        const sizes = { min: range.min, half: base + Math.floor(afterCallPot / 2), pot: base + afterCallPot, all: range.max };
        updateWager(Math.min(range.max, Math.max(range.min, sizes[button.dataset.preset])));
    });
});
$("help-button").addEventListener("click", () => $("help-dialog").showModal());
$("help-close").addEventListener("click", () => $("help-dialog").close());
const matchForm = $("match-form");
for (const [id, [name, description, path]] of Object.entries(bots)) {
    const label = element("label", "bot-choice");
    const radio = element("input");
    radio.type = "radio";
    radio.name = "agentId";
    radio.value = id;
    radio.required = true;
    const icon = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    icon.setAttribute("viewBox", "0 0 24 24");
    icon.setAttribute("aria-hidden", "true");
    const stroke = document.createElementNS(icon.namespaceURI, "path");
    stroke.setAttribute("d", path);
    icon.append(stroke);
    const caption = element("span");
    caption.append(element("strong", "", name), element("small", "", description));
    label.append(icon, caption, radio);
    $("bot-choices").append(label);
}

function openMatchForm() {
    const settings = state.matchSettings;
    $("opponents").hidden = $("opponents").disabled = !settings.agentId;
    for (const [name, value] of Object.entries(settings)) {
        matchForm.elements.namedItem(name).value = String(value);
    }
    matchForm.elements.bigBlind.setCustomValidity("");
    $("reset-dialog").showModal();
    $("reset-dialog").scrollTop = 0;
}

$("reset-button").addEventListener("click", openMatchForm);
$("reset-close").addEventListener("click", () => $("reset-dialog").close());
$("reset-cancel").addEventListener("click", () => $("reset-dialog").close());
$("match-defaults").addEventListener("click", () => {
    for (const input of matchForm.querySelectorAll('input[type="number"]')) input.value = input.defaultValue;
    matchForm.elements.buttonSeat.value = "0";
    matchForm.elements.bigBlind.setCustomValidity("");
});
matchForm.addEventListener("input", () => {
    const { smallBlind, bigBlind } = matchForm.elements;
    bigBlind.setCustomValidity(smallBlind.valueAsNumber > bigBlind.valueAsNumber
        ? "Большой блайнд должен быть не меньше малого." : "");
});
matchForm.addEventListener("submit", (event) => {
    event.preventDefault();
    if (busy || !state || !$("reset-dialog").open) return;
    const fields = Object.fromEntries(new FormData(matchForm));
    for (const input of matchForm.querySelectorAll('input[type="number"]')) {
        fields[input.name] = String(input.valueAsNumber);
    }
    $("reset-dialog").close();
    request("new", fields);
});
document.querySelectorAll("dialog").forEach((dialog) => {
    dialog.addEventListener("click", (event) => { if (event.target === dialog) { const box = dialog.getBoundingClientRect(); if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) dialog.close(); } });
});
request("state");
