import { expect, test } from '@playwright/test';

test.use({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });

async function registerAndSeed(page: any) {
  const suffix = `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const tenantName = `mobile-auth-${suffix}`;
  const email = `mobile-admin-${suffix}@example.test`;
  const password = 'correct horse battery staple';

  await page.goto('/register');
  await page.getByLabel('Tenant name').fill(tenantName);
  await page.getByLabel('Display name').fill('Mobile Dispatch');
  await page.getByLabel('Admin name').fill('Mobile Admin');
  await page.getByLabel('Admin email').fill(email);
  await page.getByLabel('Admin password').fill(password);
  await page.getByLabel('Timezone').fill('Europe/London');
  await page.getByRole('button', { name: 'Register tenant' }).click();
  await expect(page.getByRole('heading', { name: 'Tenant registered' })).toBeVisible();

  await page.goto('/login');
  await page.getByLabel('Email').fill(email);
  await page.getByLabel('Password').fill(password);
  await page.getByLabel('Tenant name').fill(tenantName);
  await page.getByRole('button', { name: 'Log in' }).click();
  await expect(page.getByRole('heading', { name: 'Dispatch Board' })).toBeVisible();

  await page.getByRole('link', { name: 'Technicians' }).click();
  await page.getByLabel('Import skills CSV').fill('code,name\nelectrical,Electrical\nhvac,HVAC\nemergency_response,Emergency Response\n');
  await page.getByRole('button', { name: 'Import skills' }).click();
  await page.getByLabel('Import technicians CSV').fill('external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status\nTECH-A,Aisha Khan,51.500000,-0.120000,480,true,active\nTECH-B,Ben Local,51.490000,-0.100000,480,true,active\n');
  await page.getByRole('button', { name: 'Import technicians' }).click();
  await page.getByLabel('Import technician skills CSV').fill('technician_external_ref,skill_code,level\nTECH-A,electrical,expert\nTECH-A,hvac,certified\nTECH-A,emergency_response,certified\nTECH-B,electrical,expert\nTECH-B,hvac,certified\n');
  await page.getByRole('button', { name: 'Import technician skills' }).click();

  await page.getByRole('link', { name: 'Jobs' }).click();
  await page.getByLabel('Import jobs CSV').fill('external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-A,repair,high,ready,51.510000,-0.110000,60,2026-06-05T12:00:00Z,electrical|hvac\nJOB-ER,emergency_callout,emergency,ready,51.520000,-0.115000,45,2026-06-05T10:00:00Z,hvac|emergency_response\n');
  await page.getByRole('button', { name: 'Import jobs' }).click();
  await page.getByLabel('Import travel matrix CSV').fill('origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-A-home,JOB-A,12,4.0,csv,2026-06-05T08:00:00Z\nTECH-A-home,JOB-ER,9,3.0,csv,2026-06-05T08:00:00Z\nTECH-B-home,JOB-A,6,2.0,csv,2026-06-05T08:00:00Z\n');
  await page.getByRole('button', { name: 'Import travel matrix' }).click();
}

test('authenticated mobile users can review plan detail, decide approvals, and emergency replan', async ({ page }) => {
  await registerAndSeed(page);
  await page.getByRole('link', { name: 'Board' }).click();
  await page.getByRole('button', { name: 'Run solve' }).click();
  await expect(page.getByRole('heading', { name: /Plan Detail/ })).toBeVisible();
  await expect(page.locator('table')).toContainText('rejected_technicians');

  await page.getByLabel(/Override technician/).first().fill('TECH-B');
  await page.getByLabel(/Override note/).first().fill('Mobile emergency local override');
  await page.getByRole('button', { name: /Override assignment/ }).first().click();
  await expect(page.getByText('Assignment override saved', { exact: false }).first()).toBeVisible();

  await page.getByRole('button', { name: 'Emergency replan' }).click();
  await expect(page.getByRole('heading', { name: /Plan Detail/ })).toBeVisible();

  await page.getByRole('button', { name: /Request approval/ }).first().click();
  await page.getByRole('link', { name: 'Approvals' }).click();
  await expect(page.getByRole('heading', { name: 'Approval Queue' })).toBeVisible();
  await expect(page.locator('table')).toContainText('pending');
  await page.getByLabel(/Approval decision note/).first().fill('Mobile approval decision');
  await page.getByRole('button', { name: 'Reject locally' }).first().click();
  await expect(page.getByText('Approval rejected', { exact: false }).first()).toBeVisible();

  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  expect(overflow).toBeLessThanOrEqual(0);
});
