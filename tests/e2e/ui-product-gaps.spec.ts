import { expect, test } from '@playwright/test';

async function registerAndLogin(page: any) {
  const suffix = `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const tenantName = `ui-gap-${suffix}`;
  const email = `ui-gap-admin-${suffix}@example.test`;
  const password = 'correct horse battery staple';

  await page.goto('/register');
  await page.getByLabel('Tenant name').fill(tenantName);
  await page.getByLabel('Display name').fill('UI Gap Dispatch');
  await page.getByLabel('Admin name').fill('UI Gap Admin');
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
}

test('UI closes product gaps: edits, settings, plan controls, approvals, audit/replay downloads', async ({ page }) => {
  await registerAndLogin(page);

  await page.getByRole('link', { name: 'Technicians' }).click();
  await page.getByLabel('Import skills CSV').fill('code,name\nelectrical,Electrical\nhvac,HVAC\nemergency_response,Emergency Response\n');
  await page.getByRole('button', { name: 'Import skills' }).click();
  await page.getByLabel('Import technicians CSV').fill('external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status\nTECH-A,Aisha Khan,51.500000,-0.120000,480,true,active\nTECH-B,Ben Local,51.490000,-0.100000,480,true,active\n');
  await page.getByRole('button', { name: 'Import technicians' }).click();
  await page.getByLabel('Import technician skills CSV').fill('technician_external_ref,skill_code,level\nTECH-A,electrical,expert\nTECH-A,hvac,certified\nTECH-A,emergency_response,certified\nTECH-B,electrical,expert\nTECH-B,hvac,certified\n');
  await page.getByRole('button', { name: 'Import technician skills' }).click();
  await expect(page.locator('table')).toContainText('TECH-B');

  await page.getByLabel(/Capacity minutes for TECH-A/).fill('420');
  await page.getByRole('button', { name: /Save technician TECH-A/ }).click();
  await expect(page.getByText('Technician updated', { exact: false }).first()).toBeVisible();
  await expect(page.locator('table')).toContainText('420');

  await page.getByRole('link', { name: 'Jobs' }).click();
  await page.getByLabel('Import jobs CSV').fill('external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-A,repair,high,ready,51.510000,-0.110000,60,2026-06-05T12:00:00Z,electrical|hvac\nJOB-ER,emergency_callout,emergency,ready,51.520000,-0.115000,45,2026-06-05T10:00:00Z,hvac|emergency_response\n');
  await page.getByRole('button', { name: 'Import jobs' }).click();
  await page.getByLabel('Import travel matrix CSV').fill('origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-A-home,JOB-A,12,4.0,csv,2026-06-05T08:00:00Z\nTECH-A-home,JOB-ER,9,3.0,csv,2026-06-05T08:00:00Z\nTECH-B-home,JOB-A,6,2.0,csv,2026-06-05T08:00:00Z\n');
  await page.getByRole('button', { name: 'Import travel matrix' }).click();
  await page.getByLabel(/Duration minutes for JOB-A/).fill('75');
  await page.getByRole('button', { name: /Save job JOB-A/ }).click();
  await expect(page.getByText('Job updated', { exact: false }).first()).toBeVisible();
  await expect(page.locator('table')).toContainText('75');

  await page.getByRole('link', { name: 'Settings' }).click();
  await page.getByLabel('Travel weight').fill('1.25');
  await page.getByLabel('Overtime weight').fill('2.5');
  await page.getByLabel('SLA weight').fill('3.0');
  await page.getByRole('button', { name: 'Save objective weights' }).click();
  await expect(page.getByText('Objective weights updated', { exact: false }).first()).toBeVisible();
  await expect(page.getByLabel('Travel weight')).toHaveValue('1.25');
  await expect(page.getByLabel('Overtime weight')).toHaveValue('2.5');
  await expect(page.getByLabel('SLA weight')).toHaveValue('3.0');

  await page.getByRole('link', { name: 'Board' }).click();
  await page.getByRole('button', { name: 'Run solve' }).click();
  await expect(page.getByRole('heading', { name: /Plan Detail/ })).toBeVisible();
  await expect(page.getByRole('button', { name: /Freeze assignment/ }).first()).toBeVisible();
  await expect(page.getByRole('button', { name: /Override assignment/ }).first()).toBeVisible();
  await expect(page.getByRole('button', { name: 'Emergency replan' })).toBeVisible();

  await page.getByLabel(/Override technician/).first().fill('TECH-B');
  await page.getByLabel(/Override note/).first().fill('Emergency local knowledge override');
  await page.getByRole('button', { name: /Override assignment/ }).first().click();
  await expect(page.getByText('Assignment override saved', { exact: false }).first()).toBeVisible();
  await expect(page.locator('table')).toContainText('TECH-B');

  await page.getByRole('button', { name: /Freeze assignment/ }).first().click();
  await expect(page.getByText('Assignment frozen', { exact: false }).first()).toBeVisible();
  await page.getByRole('button', { name: /Unfreeze assignment/ }).first().click();
  await expect(page.getByText('Assignment unfrozen', { exact: false }).first()).toBeVisible();

  await page.getByRole('button', { name: 'Emergency replan' }).click();
  await expect(page.getByRole('heading', { name: /Plan Detail/ })).toBeVisible();

  await page.getByRole('button', { name: /Request approval/ }).first().click();
  await page.getByRole('link', { name: 'Approvals' }).click();
  await expect(page.locator('table')).toContainText('pending');
  await page.getByLabel(/Approval decision note/).first().fill('Supervisor approved locally');
  await page.getByRole('button', { name: 'Approve locally' }).first().click();
  await expect(page.getByText('Approval approved', { exact: false }).first()).toBeVisible();
  await expect(page.locator('table')).toContainText('approved');

  await page.getByRole('link', { name: 'Audit', exact: true }).click();
  await page.getByLabel('Filter reason').selectOption('local_knowledge');
  await page.getByRole('button', { name: 'Apply audit filter' }).click();
  await expect(page.locator('table')).toContainText('local_knowledge');
  const auditDownload = page.waitForEvent('download');
  await page.getByRole('link', { name: 'Export filtered audit packet' }).click();
  expect((await auditDownload).suggestedFilename()).toContain('audit-export');

  await page.getByRole('link', { name: 'Replay' }).click();
  await page.getByRole('button', { name: 'Run replay' }).click();
  await expect(page.getByText('Replay', { exact: false }).first()).toBeVisible();
  const replayDownload = page.waitForEvent('download');
  await page.getByRole('link', { name: /Download replay/ }).first().click();
  expect((await replayDownload).suggestedFilename()).toContain('replay-');
  await page.context().close();
});
