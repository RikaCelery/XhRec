// Regression for the restored quick-delete filmstrip page.
// Same disposable server / Playwright env as check-editor.cjs:
// PLAYWRIGHT_MODULE=/path/to/playwright XHCUT_TEST_URL=http://localhost:18092 node cutter/check-quick.cjs
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const assert = require('node:assert/strict');
const base = process.env.XHCUT_TEST_URL || 'http://localhost:18092';

(async () => {
    const browser = await chromium.launch({ channel: 'chrome', headless: true });
    try {
        const page = await browser.newPage({ viewport: { width: 1500, height: 1000 } });
        const errors = [];
        page.on('pageerror', e => errors.push(e.message));

        await page.goto(base + '/', { waitUntil: 'networkidle' });
        const quickLink = page.locator('header a[href="/quick"]');
        assert.equal(await quickLink.count(), 1, 'editor header must expose the quick-delete link');
        assert.equal((await quickLink.textContent()).trim(), '快速删除');

        await page.goto(base + '/quick', { waitUntil: 'networkidle' });
        await page.waitForSelector('header');
        assert((await page.locator('header').innerText()).includes('快速删除'));
        assert.equal(await page.locator('a[href="/"]').count() >= 1, true);
        // The test recording has no .event sidecar; clear the default "有 .event" filter.
        const eventFilter = page.locator('label', { hasText: '有 .event' }).locator('input[type="checkbox"]');
        if (await eventFilter.count()) await eventFilter.uncheck();
        await page.waitForSelector('[data-strip="1"] img');
        const strips = page.locator('[data-strip="1"]');
        assert((await strips.count()) >= 1, 'quick page must render one filmstrip per recording');
        await page.waitForFunction(() => {
            const imgs = [...document.querySelectorAll('[data-strip="1"] img')];
            return imgs.length >= 1 && imgs.some(i => i.complete && i.naturalWidth > 0);
        }, null, { timeout: 30000 });
        const thumbCount = await page.locator('[data-strip="1"] img').count();
        assert(thumbCount >= 1, 'filmstrip must show extracted thumbnails');
        // The preview rail follows the active row; activation is pointerenter on the strip.
        await page.locator('[data-strip="1"]').first().hover();
        await page.waitForFunction(() => {
            const imgs = [...document.querySelectorAll('aside img')];
            return imgs.length >= 1 && imgs.some(i => i.complete && i.naturalWidth > 0);
        }, null, { timeout: 30000 });
        console.log('PASS quick-delete filmstrip page renders thumbnail tracks and frame preview (' + thumbCount + ' cells)');

        await page.goto(base + '/?page=quick', { waitUntil: 'networkidle' });
        await page.waitForSelector('header');
        assert((await page.locator('header').innerText()).includes('快速删除'));
        assert.equal(errors.length, 0, 'page errors: ' + errors.join('; '));
        console.log('PASS legacy ?page=quick URL and no page errors');
    } finally {
        await browser.close();
    }
})().catch(e => { console.error(e); process.exit(1); });
