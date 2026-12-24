// P0.3.7. Run against a local PokerBabyWeb with the standard opponents.
const assert = require("node:assert/strict");
const { chromium } = require("playwright-core");

async function checkMatch() {
    const port = Number(process.argv[2] ?? 8080);
    assert(Number.isInteger(port) && port > 0 && port <= 65535, "Expected a local port");
    const url = "http://127.0.0.1:" + port;
    const browser = await chromium.launch({ channel: "chrome", headless: true });
    try {
        const context = await browser.newContext();
        context.setDefaultTimeout(10000);
        const page = await context.newPage();
        const errors = [];
        page.on("pageerror", error => errors.push(error));
        const field = name => page.locator(`#match-form [name="${name}"]`);
        const start = async () => {
            const [response] = await Promise.all([
                page.waitForResponse(url + "/api/new"),
                page.click("#reset-confirm")
            ]);
            assert.equal(response.status(), 200);
            await page.locator("#reset-button:enabled").waitFor();
            return response.json();
        };
        await page.goto(url);
        await page.click("#reset-button");
        assert.equal(await field("agentId").count(), 5);
        await page.check('[value="aggressive-v1"]');
        await page.click("#reset-cancel");
        await page.click("#reset-button");
        assert(await page.isChecked('[value="heuristic-v1"]'));
        await page.check('[value="calling-v1"]');
        await page.check('[name="buttonSeat"][value="1"]');
        await field("humanStack").fill("600");
        await field("botStack").fill("350");
        await field("smallBlind").fill("15");
        await field("bigBlind").fill("10");
        await page.click("#reset-confirm");
        assert(await page.isVisible("#reset-dialog"));
        assert(await page.isVisible('[name="bigBlind"]:invalid'));
        await field("smallBlind").fill("5");
        const first = await start();
        assert.equal(first.version, 1);
        assert.equal(first.matchSettings.agentId, "calling-v1");
        assert.deepEqual(first.stacks, [590, 340]);
        assert.equal(first.pot, 20);
        await page.reload();
        await page.locator("#reset-button:enabled").waitFor();
        assert.match(await page.innerText("#bot-name"), /Пассивный/);
        assert(await page.isVisible("#bot-dealer"));
        await page.click("#replay-open");
        await page.locator("#replay-controls").waitFor();
        assert.match(await page.innerText("#bot-name"), /Пассивный/);
        await page.click("#replay-exit");

        await page.setViewportSize({ width: 375, height: 812 });
        await page.click("#reset-button");
        assert.equal(await field("humanStack").inputValue(), "600");
        assert(await page.isChecked('[value="calling-v1"]'));
        await page.click("#match-defaults");
        assert.equal(await field("bigBlind").inputValue(), "100");
        assert(await page.isChecked('[name="buttonSeat"][value="0"]'));
        await field("humanStack").fill("50");
        await field("botStack").fill("100");
        await page.check('[value="tight-v1"]');
        const short = await start();
        assert.equal(short.complete, true);
        assert.equal(short.history.some(event => event.type === "action"), false);
        assert.match(await page.innerText("#bot-name"), /Тайтовый/);
        await page.click(short.matchOver ? "#next-button" : "#reset-button");
        assert.equal(await field("humanStack").inputValue(), "50");
        assert(await page.isChecked('[value="tight-v1"]'));
        assert.deepEqual(errors, []);
        console.log("P0.3.7 OK · Chrome " + browser.version());
    } finally {
        await browser.close();
    }
}

checkMatch().catch(error => {
    console.error(error);
    process.exitCode = 1;
});
