import { expect, test } from '@playwright/test';

test('health smoke reaches the real HTTP server', async ({ request }) => {
  const response = await request.get('/health');
  expect(response.status()).toBe(200);
  expect(response.headers()['content-type']).toContain('application/json');
  await expect(response.json()).resolves.toEqual({
    status: 'ok',
    service: 'field-service-dispatch-optimization-engine',
  });
});

test('unknown paths do not return a false-positive health response', async ({ request }) => {
  const response = await request.get('/unknown');
  expect(response.status()).toBe(404);
});
