// С-08. Run against a local PokerBabyWeb with the default opponent.
const assert = require("node:assert/strict");
const { chromium } = require("playwright-core");

async function checkTabs() {
    const port = Number(process.argv[2] ?? 8091);
    assert(Number.isInteger(port) && port > 0 && port <= 65535, "Expected a local port");
    const url = "http://127.0.0.1:" + port;
    const browser = await chromium.launch({ channel: "chrome", headless: true });
    try {
        const context = await browser.newContext();
        context.setDefaultTimeout(10000);
        const first = await context.newPage();
        await first.goto(url);
        // Wait for the session cookie before opening the second tab.
        await first.locator("#replay-open").click();
        for (let step = 0; step < 4; step++) {
            await first.locator("#replay-next").click();
        }
        await first.locator("#resume-button").click();
        await first.locator("#resume-dialog").waitFor();

        const second = await context.newPage();
        await second.goto(url);
        const [fold] = await Promise.all([
            second.waitForResponse(url + "/api/action"),
            second.locator("#fold-button").click()
        ]);
        assert.equal(fold.status(), 200);
        const [resume, refresh] = await Promise.all([
            first.waitForResponse(url + "/api/resume"),
            first.waitForResponse(url + "/api/state"),
            first.locator("#resume-confirm").click()
        ]);
        assert.equal(resume.status(), 409);
        assert.equal((await resume.json()).code, "STALE_VERSION");
        assert.equal(refresh.status(), 200);
        const state = await refresh.json();
        assert.deepEqual(state, await fold.json());
        assert.equal(state.version, 1);
        assert.equal(state.handNumber, 1);
        assert.equal(state.complete, true);
        assert.equal(state.pot, 0);
        assert.deepEqual(state.stacks, [9950, 10050]);
        assert.deepEqual(state.opponentCards, []);
        const amounts = type => state.history.filter(e => e.type === type).map(e => e.amount);
        assert.deepEqual(amounts("return_uncalled"), [50]);
        assert.deepEqual(amounts("payout"), [100]);

        await first.locator("#error").waitFor();
        assert.match(await first.locator("#error").innerText(), /Стол изменился/);
        assert(await first.locator("#resume-dialog").isHidden());
        assert(await first.locator("#replay-controls").isHidden());
        assert.match(await first.locator("#hand-label").innerText(), /№\s*1$/);
        const stack = async id => Number((await first.locator(id).innerText()).replace(/\s/g, ""));
        assert.equal(await stack("#human-stack"), 9950);
        assert.equal(await stack("#bot-stack"), 10050);
        assert.equal(await first.locator("#bot-cards .back").count(), 2);
        await first.locator("#next-button:enabled").waitFor();
        console.log("С-08 OK · Chrome " + browser.version() + " · 409 STALE_VERSION · 9950 / 10050");
    } finally {
        await browser.close();
    }
}

checkTabs().catch(error => {
    console.error(error);
    process.exitCode = 1;
});
