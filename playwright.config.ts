import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: './tests/e2e',
  timeout: 30_000,
  use: {
    baseURL: process.env.APP_BASE_URL ?? 'http://127.0.0.1:18080',
  },
  webServer: {
    command: 'sbt run',
    url: 'http://127.0.0.1:18080/health',
    reuseExistingServer: false,
    timeout: 120_000,
    env: {
      APP_ENV: 'test',
      APP_BASE_URL: 'http://127.0.0.1:18080',
      PORT: '18080',
      SELF_REGISTRATION_ENABLED: 'true',
      JWT_SECRET: 'playwright-jwt-secret',
      API_KEY_PEPPER: 'playwright-api-key-pepper',
      DATABASE_URL: 'jdbc:postgresql://localhost:55432/field_dispatch?user=field_dispatch&password=field_dispatch',
      REDIS_URL: 'redis://localhost:6379',
      NOTIFICATION_HUB_ENABLED: 'false',
      WORKFLOW_ENGINE_ENABLED: 'false',
    },
  },
});
