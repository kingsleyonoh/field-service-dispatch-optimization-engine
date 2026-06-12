import { expect, test } from '@playwright/test';

async function registerTenant(request: any) {
  const suffix = `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const registration = await request.post('/api/tenants/register', {
    data: {
      tenant_name: `phase3-${suffix}`,
      legal_name: 'Phase 3 Field Ops Ltd',
      full_legal_name: 'Phase 3 Field Operations Limited',
      display_name: 'Phase 3 Dispatch',
      timezone: 'Europe/London',
      contact_email: `phase3-${suffix}@example.test`,
      admin_email: `phase3-admin-${suffix}@example.test`,
      admin_password: 'correct horse battery staple',
      admin_name: 'Phase 3 Admin',
    },
  });
  expect(registration.status()).toBe(201);
  const body = await registration.json();
  const login = await request.post('/api/auth/login', {
    data: { email: `phase3-admin-${suffix}@example.test`, password: 'correct horse battery staple' },
  });
  expect(login.status()).toBe(200);
  return { apiKey: body.api_key as string, token: (await login.json()).token as string };
}

test('Phase 3 journey: import -> solve -> inspect -> accept -> emergency replan -> override -> audit', async ({ request }) => {
  const { apiKey, token } = await registerTenant(request);
  const csvHeaders = { 'X-API-Key': apiKey, 'Content-Type': 'text/csv' };
  const apiHeaders = { 'X-API-Key': apiKey };
  const jwtHeaders = { Authorization: `Bearer ${token}` };

  await expect((await request.post('/api/imports/skills', { headers: csvHeaders, data: 'code,name\nelectrical,Electrical\nhvac,HVAC\nemergency_response,Emergency Response\n' })).json()).resolves.toMatchObject({ success_count: 3 });
  await expect((await request.post('/api/imports/technicians', { headers: csvHeaders, data: 'external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status\nTECH-A,Aisha Khan,51.500000,-0.120000,480,true,active\nTECH-B,Ben Local,51.490000,-0.100000,480,true,active\n' })).json()).resolves.toMatchObject({ success_count: 2 });
  await expect((await request.post('/api/imports/technician_skills', { headers: csvHeaders, data: 'technician_external_ref,skill_code,level\nTECH-A,electrical,expert\nTECH-A,hvac,certified\nTECH-A,emergency_response,certified\nTECH-B,electrical,expert\nTECH-B,hvac,certified\n' })).json()).resolves.toMatchObject({ success_count: 5 });
  await expect((await request.post('/api/imports/jobs', { headers: csvHeaders, data: 'external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-A,repair,high,ready,51.510000,-0.110000,60,2026-06-05T12:00:00Z,electrical|hvac\nJOB-ER,emergency_callout,emergency,ready,51.520000,-0.115000,45,2026-06-05T10:00:00Z,hvac|emergency_response\n' })).json()).resolves.toMatchObject({ success_count: 2 });
  await expect((await request.post('/api/imports/travel_matrix', { headers: csvHeaders, data: 'origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-A-home,JOB-A,12,4.0,csv,2026-06-05T08:00:00Z\nTECH-A-home,JOB-ER,9,3.0,csv,2026-06-05T08:00:00Z\nTECH-B-home,JOB-A,6,2.0,csv,2026-06-05T08:00:00Z\n' })).json()).resolves.toMatchObject({ success_count: 3 });

  const solve = await request.post('/api/plans', { headers: apiHeaders, data: { planning_window_start: '2026-06-05T08:00:00Z', planning_window_end: '2026-06-05T18:00:00Z' } });
  expect(solve.status()).toBe(201);
  const plan = await solve.json();
  expect(['ready', 'partially_ready']).toContain(plan.status);

  const detail = await request.get(`/api/plans/${plan.plan_id}`, { headers: apiHeaders });
  expect(detail.status()).toBe(200);
  const detailBody = await detail.json();
  expect(JSON.stringify(detailBody)).toContain('rejected_technicians');
  const assignment = detailBody.assignments.find((row: any) => row.job_external_ref === 'JOB-A');
  expect(assignment.assignment_id).toMatch(/[0-9a-f-]+/);

  const accept = await request.post(`/api/plans/${plan.plan_id}/accept`, { headers: apiHeaders, data: {} });
  expect(accept.status()).toBe(200);
  await expect(accept.json()).resolves.toMatchObject({ status: 'accepted' });

  const replan = await request.post('/api/plans', { headers: apiHeaders, data: { planning_window_start: '2026-06-05T08:00:00Z', planning_window_end: '2026-06-05T18:00:00Z' } });
  expect(replan.status()).toBe(201);

  const override = await request.post(`/api/assignments/${assignment.assignment_id}/override`, {
    headers: jwtHeaders,
    data: { technician_external_ref: 'TECH-B', reason_code: 'local_knowledge', note: 'Emergency replan local knowledge override', expected_version: assignment.lock_version + 1 },
  });
  expect(override.status()).toBe(200);
  const overrideBody = await override.text();
  expect(overrideBody).toContain('previous_state');
  expect(overrideBody).toContain('TECH-B');

  const audit = await request.get('/api/audit', { headers: jwtHeaders });
  expect(audit.status()).toBe(200);
  const auditText = await audit.text();
  expect(auditText).toContain('assignment_override');
  expect(auditText).toContain('previous_state');
  expect(auditText).toContain('new_state');
});

test('mobile viewport renders Phase 3 semantic UI states', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/');
  await expect(page.getByRole('heading', { name: /Dispatch Board/ })).toBeVisible();
  await expect(page.locator('[data-state="permission-denied"]')).toBeVisible();
  await expect(page.locator('table')).toBeVisible();
});
