import { expect, test } from '@playwright/test';

const workerDir = process.env.KLEVAR_MESH_WORKER_DIR ?? 'test-results';

test('frontend quality audit: mobile fit, semantic states, focus visibility, console clean', async ({ page }) => {
  const consoleErrors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') consoleErrors.push(message.text());
  });
  page.on('pageerror', (error) => consoleErrors.push(error.message));

  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/');

  await expect(page.getByRole('heading', { name: /Dispatch Board/ })).toBeVisible();
  await expect(page.locator('[data-state="permission-denied"]')).toBeVisible();
  await expect(page.locator('table')).toBeVisible();
  await expect(page.getByRole('link', { name: 'Replay' })).toBeVisible();
  await page.getByRole('link', { name: 'Replay' }).click();
  await expect(page.getByRole('heading', { name: /Replay Benchmarks/ })).toBeVisible();
  await expect(page.locator('th').first()).toBeVisible();

  const noHorizontalOverflow = await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1);
  expect(noHorizontalOverflow).toBeTruthy();

  const firstFocusable = page.locator('a[href], button, input, select, textarea, [tabindex]:not([tabindex="-1"])').first();
  await firstFocusable.focus();
  const focusStyle = await firstFocusable.evaluate((element) => {
    const style = window.getComputedStyle(element as HTMLElement);
    return {
      outlineStyle: style.outlineStyle,
      outlineWidth: style.outlineWidth,
      boxShadow: style.boxShadow,
    };
  });
  expect(
    focusStyle.outlineStyle !== 'none' ||
      focusStyle.outlineWidth !== '0px' ||
      (focusStyle.boxShadow && focusStyle.boxShadow !== 'none'),
  ).toBeTruthy();

  await page.screenshot({ path: `${workerDir}/mobile-dispatch-board.png`, fullPage: true });
  expect(consoleErrors).toEqual([]);
});
