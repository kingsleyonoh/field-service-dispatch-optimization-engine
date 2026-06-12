import { defineConfig } from '@playwright/test';

const appBaseUrl = process.env.APP_BASE_URL ?? 'http://127.0.0.1:18080';
const appPort = process.env.PORT ?? (new URL(appBaseUrl).port || '18080');
const databaseUrl =
  process.env.DATABASE_URL ??
  'jdbc:postgresql://localhost:56543/field_dispatch?user=field_dispatch&password=field_dispatch';
const redisUrl = process.env.REDIS_URL ?? 'redis://localhost:56379';

export default defineConfig({
  testDir: './tests/e2e',
  timeout: 30_000,
  use: {
    baseURL: appBaseUrl,
  },
  webServer: {
    command: 'sbt run',
    url: new URL('/health', appBaseUrl).toString(),
    reuseExistingServer: false,
    timeout: 120_000,
    env: {
      APP_ENV: process.env.APP_ENV ?? 'test',
      APP_BASE_URL: appBaseUrl,
      PORT: appPort,
      SELF_REGISTRATION_ENABLED: process.env.SELF_REGISTRATION_ENABLED ?? 'true',
      JWT_SECRET: process.env.JWT_SECRET ?? 'playwright-jwt-secret',
      API_KEY_PEPPER: process.env.API_KEY_PEPPER ?? 'playwright-api-key-pepper',
      DATABASE_URL: databaseUrl,
      REDIS_URL: redisUrl,
      NOTIFICATION_HUB_ENABLED: process.env.NOTIFICATION_HUB_ENABLED ?? 'false',
      WORKFLOW_ENGINE_ENABLED: process.env.WORKFLOW_ENGINE_ENABLED ?? 'false',
    },
  },
});
