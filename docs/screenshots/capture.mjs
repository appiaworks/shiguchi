// Captures the doc screenshots (graphiql, swagger-ui, grpc-ui-*) from samples/sample-jpa-backend
// (sample content only; the console shots need the ui starter, see README.md).
// Usage: see docs/screenshots/README.md
import { chromium } from 'playwright';

const base = process.env.BASE_URL ?? 'http://localhost:8181';
// Optional second gateway whose Library service carries relationships (grpc-ui-relationships.png).
const relBase = process.env.REL_BASE_URL;
const out = process.env.OUT_DIR ?? 'docs/images/'; // run from the repo root
const size = { width: 1280, height: 800 };

const browser = await chromium.launch();
const ctx = await browser.newContext({ permissions: ['clipboard-read', 'clipboard-write'], viewport: size, colorScheme: 'light', deviceScaleFactor: 2 });
const page = await ctx.newPage();

// GraphiQL: a connection query with a field selection, run and shown with its result.
const query = `{
  books(first: 3, sort: [{ field: "title", sortOrder: SORT_ORDER_ASC }]) {
    edges { node { id title } }
    pageInfo { hasNextPage endCursor }
  }
}`;
await page.goto(`${base}/graphiql`);
const editor = page.locator('.graphiql-query-editor').first();
await editor.waitFor({ timeout: 60000 });
await page.waitForTimeout(6000);
// Paste rather than type: the editor auto-closes braces and auto-indents typed text.
await page.evaluate((q) => navigator.clipboard.writeText(q), query);
await editor.click();
await page.keyboard.press('Control+A');
await page.keyboard.press('Control+V');
await page.keyboard.press('Control+Enter'); // run from the editor; the console's page has no stable run-button hook
await page.waitForTimeout(4000);
if (process.env.DEBUG_SHOT) await page.screenshot({ path: process.env.DEBUG_SHOT });
await page.locator('.graphiql-response').getByText('Dune').first().waitFor({ timeout: 30000 });
await page.screenshot({ path: `${out}graphiql.png` });

// Swagger UI: the operation list with the first operation expanded.
await page.goto(`${base}/swagger-ui/index.html`);
await page.locator('.opblock-summary').first().waitFor({ timeout: 60000 });
await page.locator('.opblock-summary').first().click();
await page.locator('.opblock-body .parameters-container, .opblock-body .responses-wrapper').first().waitFor({ timeout: 30000 });
await page.waitForTimeout(500);
await page.screenshot({ path: `${out}swagger-ui.png` });

// gRPC console (dark theme, 1180x800). Needs shiguchi.ui.enabled=true on the same gateway.
const consolePage = await (await browser.newContext({ permissions: ['clipboard-read', 'clipboard-write'], viewport: { width: 1180, height: 800 }, deviceScaleFactor: 2 })).newPage();
const open = async (url, method) => {
  await consolePage.goto(url);
  await consolePage.getByText(method, { exact: true }).first().waitFor({ timeout: 60000 });
};
const pick = async (method) => {
  await consolePage.getByText(method, { exact: true }).first().click();
  await consolePage.getByRole('button', { name: 'Send' }).waitFor();
};
const send = async () => {
  await consolePage.getByRole('button', { name: 'Send' }).click();
  await consolePage.locator('text=/^(OK|NOT_FOUND)$/').first().waitFor({ timeout: 30000 });
  await consolePage.waitForTimeout(800);
};
const shot = (name, clip) => consolePage.screenshot({ path: `${out}${name}.png`, clip });

await open(`${base}/grpc-ui/`, 'ListBooks');
await shot('grpc-ui-home');
await shot('grpc-ui-tree', { x: 0, y: 40, width: 258, height: 230 });
await pick('ListBooks');
await shot('grpc-ui-request');
await send();
await shot('grpc-ui-invoke');
await shot('grpc-ui-response');

// NOT_FOUND: GetBook with {"id": 99}. Needs a GetBook method on the backend (the sample has none yet).
if (await consolePage.getByText('GetBook', { exact: true }).count()) {
  await pick('GetBook');
  await consolePage.getByText('JSON', { exact: true }).first().click();
  await consolePage.evaluate(() => navigator.clipboard.writeText('{"id": 99}'));
  await consolePage.locator('.cm-content, .monaco-editor, textarea').first().click();
  await consolePage.keyboard.press('Control+A');
  await consolePage.keyboard.press('Control+V');
  await send();
  await shot('grpc-ui-error');
} else console.warn('no GetBook method: grpc-ui-error.png skipped');

// Relationships: the output schema of ListBooks on a gateway whose Library service declares them.
if (relBase) {
  await open(`${relBase}/grpc-ui/`, 'ListBooks');
  await consolePage.setViewportSize({ width: 1280, height: 800 });
  await pick('ListBooks');
  await consolePage.getByText('OUTPUT SCHEMA', { exact: true }).first().click();
  await consolePage.waitForTimeout(500);
  await shot('grpc-ui-relationships');
}

await browser.close();
