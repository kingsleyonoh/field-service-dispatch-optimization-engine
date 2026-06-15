import { expect, test } from '@playwright/test';

test('browser UI journey: register, login, import, solve, accept, and audit', async ({ page }) => {
  const suffix = `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const tenantName = `ui-${suffix}`;
  const email = `ui-admin-${suffix}@example.test`;
  const password = 'correct horse battery staple';

  await page.goto('/register');
  await page.getByLabel('Tenant name').fill(tenantName);
  await page.getByLabel('Display name').fill('UI Dispatch');
  await page.getByLabel('Admin name').fill('UI Admin');
  await page.getByLabel('Admin email').fill(email);
  await page.getByLabel('Admin password').fill(password);
  await page.getByLabel('Timezone').fill('Europe/London');
  await page.getByRole('button', { name: 'Register tenant' }).click();
  await expect(page.getByRole('heading', { name: 'Tenant registered' })).toBeVisible();
  await expect(page.locator('body')).toContainText('api_key');

  await page.goto('/login');
  await page.getByLabel('Email').fill(email);
  await page.getByLabel('Password').fill(password);
  await page.getByLabel('Tenant name').fill(tenantName);
  await page.getByRole('button', { name: 'Log in' }).click();
  await expect(page).toHaveURL(/\/$/);
  await expect(page.getByRole('heading', { name: 'Dispatch Board' })).toBeVisible();
  await expect(page.locator('body')).toContainText('UI Dispatch');

  await page.getByRole('link', { name: 'Technicians' }).click();
  await page.getByRole('button', { name: 'Import skills' }).click();
  await expect(page).toHaveURL(/\/technicians/);
  await page.getByRole('button', { name: 'Import technicians' }).click();
  await page.getByRole('button', { name: 'Import technician skills' }).click();
  await expect(page.locator('table')).toContainText('TECH-A');

  await page.getByRole('link', { name: 'Jobs' }).click();
  await page.getByRole('button', { name: 'Import jobs' }).click();
  await page.getByRole('button', { name: 'Import travel matrix' }).click();
  await expect(page.locator('table')).toContainText('JOB-A');

  await page.getByRole('link', { name: 'Board' }).click();
  await page.getByRole('button', { name: 'Run solve' }).click();
  await expect(page.getByRole('heading', { name: /Plan Detail/ })).toBeVisible();
  await expect(page.locator('table')).toContainText('JOB-A');
  await expect(page.locator('table')).toContainText('rejected_technicians');

  await page.getByRole('button', { name: 'Accept plan' }).click();
  await expect(page.locator('table')).toContainText('accepted');

  await page.getByRole('link', { name: 'Audit', exact: true }).click();
  await expect(page.getByRole('heading', { name: 'Audit Log' })).toBeVisible();
  await expect(page.locator('table')).toContainText('plan_decision_accepted');
  await expect(page.locator('table')).toContainText('previous_state');
});
