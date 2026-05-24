import { expect, test } from '@playwright/test';

function field(body: string, key: string): string {
  const value = JSON.parse(body)[key];
  expect(typeof value).toBe('string');
  return value;
}

test('tenant registration returns display-once API key and /tenants/me resolves JWT and API key', async ({ request }) => {
  const suffix = `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const payload = {
    tenant_name: `e2e-${suffix}`,
    legal_name: 'E2E Field Ops Ltd',
    full_legal_name: 'E2E Field Operations Limited',
    display_name: 'E2E Dispatch',
    timezone: 'Europe/London',
    contact_email: `ops-${suffix}@example.test`,
    admin_email: `admin-${suffix}@example.test`,
    admin_password: 'correct horse battery staple',
    admin_name: 'E2E Admin',
  };

  const registration = await request.post('/api/tenants/register', { data: payload });
  expect(registration.status()).toBe(201);
  const registrationText = await registration.text();
  const apiKey = field(registrationText, 'api_key');
  expect(apiKey).toMatch(/^fsd_/);
  expect(registrationText).toContain('E2E Dispatch');

  const login = await request.post('/api/auth/login', {
    data: { email: payload.admin_email, password: payload.admin_password },
  });
  expect(login.status()).toBe(200);
  const token = field(await login.text(), 'token');
  expect(token.split('.')).toHaveLength(3);

  const meWithJwt = await request.get('/tenants/me', { headers: { Authorization: `Bearer ${token}` } });
  expect(meWithJwt.status()).toBe(200);
  const jwtBody = await meWithJwt.text();
  expect(jwtBody).toContain('E2E Field Ops Ltd');
  expect(jwtBody).toContain('Europe/London');
  expect(jwtBody).not.toContain(payload.admin_password);
  expect(jwtBody).not.toContain(apiKey);

  const meWithApiKey = await request.get('/tenants/me', { headers: { 'X-API-Key': apiKey } });
  expect(meWithApiKey.status()).toBe(200);
  expect(await meWithApiKey.text()).toContain('E2E Dispatch');
});

test('auth endpoints fail closed for missing credentials and bad login', async ({ request }) => {
  const missingTenant = await request.get('/tenants/me');
  expect(missingTenant.status()).toBe(401);
  expect(await missingTenant.text()).toContain('TENANT_CREDENTIALS_REQUIRED');

  const badLogin = await request.post('/api/auth/login', {
    data: { email: 'nobody@example.test', password: 'wrong' },
  });
  expect(badLogin.status()).toBe(401);
  expect(await badLogin.text()).toContain('INVALID_CREDENTIALS');
});
