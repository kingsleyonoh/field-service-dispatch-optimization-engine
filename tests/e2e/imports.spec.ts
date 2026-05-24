import { expect, test } from '@playwright/test';

async function registerTenant(request: any) {
  const suffix = `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const response = await request.post('/api/tenants/register', {
    data: {
      tenant_name: `import-e2e-${suffix}`,
      legal_name: 'Import E2E Field Ops Ltd',
      full_legal_name: 'Import E2E Field Operations Limited',
      display_name: 'Import E2E Dispatch',
      timezone: 'Europe/London',
      contact_email: `imports-${suffix}@example.test`,
      admin_email: `imports-admin-${suffix}@example.test`,
      admin_password: 'correct horse battery staple',
      admin_name: 'Import E2E Admin',
    },
  });
  expect(response.status()).toBe(201);
  return (await response.json()).api_key as string;
}

test('CSV import endpoints upsert tenant-scoped planning data through the real server', async ({ request }) => {
  const apiKey = await registerTenant(request);
  const headers = { 'X-API-Key': apiKey, 'Content-Type': 'text/csv' };

  const skills = await request.post('/api/imports/skills', {
    headers,
    data: 'code,name\nelectrical,Electrical\nhvac,HVAC\n',
  });
  expect(skills.status()).toBe(201);
  await expect(skills.json()).resolves.toMatchObject({ kind: 'skills', status: 'completed', success_count: 2 });

  const technicians = await request.post('/api/imports/technicians', {
    headers,
    data: 'external_ref,name,home_lat,home_lng,max_daily_minutes,overtime_allowed,status\nTECH-E2E,Aisha Khan,51.500000,-0.120000,480,true,active\n',
  });
  expect(technicians.status()).toBe(201);
  await expect(technicians.json()).resolves.toMatchObject({ kind: 'technicians', success_count: 1 });

  const mappings = await request.post('/api/imports/technician_skills', {
    headers,
    data: 'technician_external_ref,skill_code,level\nTECH-E2E,electrical,expert\nTECH-E2E,hvac,certified\n',
  });
  expect(mappings.status()).toBe(201);
  await expect(mappings.json()).resolves.toMatchObject({ kind: 'technician_skills', success_count: 2 });

  const jobs = await request.post('/api/imports/jobs', {
    headers,
    data: 'external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-E2E,repair,high,ready,51.510000,-0.110000,60,2026-05-25T10:00:00Z,electrical|hvac\n',
  });
  expect(jobs.status()).toBe(201);
  await expect(jobs.json()).resolves.toMatchObject({ kind: 'jobs', status: 'completed', success_count: 1 });

  const travel = await request.post('/api/imports/travel_matrix', {
    headers,
    data: 'origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-E2E,JOB-E2E,19,5.25,csv,2026-05-24T09:00:00Z\n',
  });
  expect(travel.status()).toBe(201);
  const travelBody = await travel.json();
  expect(travelBody).toMatchObject({ kind: 'travel_matrix', status: 'completed', success_count: 1 });

  const report = await request.get(`/api/imports/${travelBody.batch_id}`, { headers: { 'X-API-Key': apiKey } });
  expect(report.status()).toBe(200);
  await expect(report.json()).resolves.toMatchObject({ batch_id: travelBody.batch_id, kind: 'travel_matrix', row_count: 1 });
});

test('CSV import endpoints reject missing auth and preserve row-level validation errors', async ({ request }) => {
  const unauthenticated = await request.post('/api/imports/technicians', {
    headers: { 'Content-Type': 'text/csv' },
    data: 'external_ref,name\nTECH-X,X\n',
  });
  expect(unauthenticated.status()).toBe(401);
  expect(await unauthenticated.text()).toContain('TENANT_CREDENTIALS_REQUIRED');

  const apiKey = await registerTenant(request);
  const invalid = await request.post('/api/imports/jobs', {
    headers: { 'X-API-Key': apiKey, 'Content-Type': 'text/csv' },
    data: 'external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-BAD,repair,high,ready,91.0,-0.10,0,not-a-time,electrical\n',
  });
  expect(invalid.status()).toBe(201);
  const body = await invalid.text();
  expect(body).toContain('completed_with_errors');
  expect(body).toContain('lat must be between -90 and 90');
  expect(body).toContain('duration_minutes must be positive');

  const skills = await request.post('/api/imports/skills', {
    headers: { 'X-API-Key': apiKey, 'Content-Type': 'text/csv' },
    data: 'code,name\nelectrical,Electrical\n',
  });
  expect(skills.status()).toBe(201);
  const installMissingCrew = await request.post('/api/imports/jobs', {
    headers: { 'X-API-Key': apiKey, 'Content-Type': 'text/csv' },
    data: 'external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-INSTALL-E2E,install,high,ready,51.510000,-0.110000,90,2026-05-25T10:00:00Z,electrical\n',
  });
  expect(installMissingCrew.status()).toBe(201);
  const installText = await installMissingCrew.text();
  expect(installText).toContain('completed_with_errors');
  expect(installText).toContain('install requires two_person');

  const unknownSkillDraft = await request.post('/api/imports/jobs', {
    headers: { 'X-API-Key': apiKey, 'Content-Type': 'text/csv' },
    data: 'external_ref,job_type,priority,status,lat,lng,duration_minutes,sla_due_at,required_skills\nJOB-DRAFT-E2E,repair,high,ready,51.510000,-0.110000,60,2026-05-25T10:00:00Z,electrical|solar_roof\n',
  });
  expect(unknownSkillDraft.status()).toBe(201);
  await expect(unknownSkillDraft.json()).resolves.toMatchObject({
    kind: 'jobs',
    status: 'completed_with_errors',
    success_count: 1,
    error_count: 1,
  });

  const travelInvalid = await request.post('/api/imports/travel_matrix', {
    headers: { 'X-API-Key': apiKey, 'Content-Type': 'text/csv' },
    data: 'origin_key,destination_key,travel_minutes,distance_km,source,observed_at\nTECH-E2E,,0,-1,bad_source,not-a-time\n',
  });
  expect(travelInvalid.status()).toBe(201);
  const invalidTravelText = await travelInvalid.text();
  expect(invalidTravelText).toContain('completed_with_errors');
  expect(invalidTravelText).toContain('missing destination_key');
  expect(invalidTravelText).toContain('travel_minutes must be positive');
});
