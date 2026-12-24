import { expect, test } from '@playwright/test';
import { goClient, loginAs } from './helpers';

test.use({ serviceWorkers: 'block' });

test('TC-AC-13.1 review an extraction with multi-page source preview and save the edited field', async ({ page }) => {
  const summary = {
    id: 'x1',
    documentId: 'd1',
    patientId: 'p1',
    status: 'needs-review',
    docType: 'Lab',
    overallConfidence: 0.7,
    suggestedAccept: false,
    createdAt: '2026-01-01',
  };
  await page.route('**/api/v1/ai/extractions*', (route) =>
    route.fulfill({ json: { items: [summary], nextCursor: null } }),
  );
  await page.route('**/api/v1/ai/extractions/x1', (route) =>
    route.fulfill({
      json: {
        ...summary,
        fields: [
          { name: 'glucose', value: '5', unit: 'mmol', confidence: 0.8, page: 1, bbox: [0.1, 0.1, 0.2, 0.1] },
          { name: 'hba1c', value: '6.2', unit: '%', confidence: 0.92, page: 2, bbox: [0.3, 0.4, 0.2, 0.1] },
        ],
        ocr: { engine: 'test', pages: 2 },
        review: null,
      },
    }),
  );
  let contentAuthHeader: string | undefined;
  await page.route('**/api/v1/documents/d1/download-url', (route) =>
    route.fulfill({
      json: {
        url: '/api/v1/documents/d1/content',
        expiresAt: '2026-01-01T00:05:00Z',
        fileName: 'lab.pdf',
        contentType: 'application/pdf',
      },
    }),
  );
  await page.route('**/api/v1/documents/d1/content', (route) => {
    contentAuthHeader = route.request().headers()['authorization'];
    return route.fulfill({ status: 200, contentType: 'application/pdf', body: '%PDF-1.4\n%%EOF' });
  });
  await page.route('**/api/v1/ai/extractions/x1/review', async (route) => {
    expect(route.request().headers()['idempotency-key']).toBeTruthy();
    expect(route.request().postDataJSON().fields[0].value).toBe('6');
    await route.fulfill({ json: { id: 'x1', status: 'accepted', review: null } });
  });
  await page.route('**/src/mocks/browser.ts*', (route) =>
    route.fulfill({ contentType: 'application/javascript', body: 'export const worker = { start: async () => {} };' }),
  );
  await loginAs(page, 'doctor');
  await goClient(page, '/staff/extractions');
  await page.getByRole('link', { name: 'Lab · p1' }).click();
  await expect(page.getByText('Độ tin cậy thấp')).toBeVisible();

  const iframe = page.locator('iframe[title="lab.pdf"]');
  await expect(iframe).toBeVisible();
  await expect(iframe).toHaveAttribute('src', /^blob:.*#page=1$/);
  expect(contentAuthHeader).toMatch(/^Bearer /);
  await expect(page.getByText('Trang 1 / 2')).toBeVisible();
  await expect(page.getByRole('button', { name: 'Vùng đánh dấu glucose' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Vùng đánh dấu hba1c' })).toHaveCount(0);

  await page.getByLabel('Giá trị hba1c').click();
  await expect(page.getByText('Trang 2 / 2')).toBeVisible();
  await expect(iframe).toHaveAttribute('src', /^blob:.*#page=2$/);
  await expect(page.getByRole('button', { name: 'Vùng đánh dấu hba1c' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Vùng đánh dấu hba1c' })).toHaveAttribute('aria-pressed', 'true');
  await expect(page.getByRole('button', { name: 'Vùng đánh dấu glucose' })).toHaveCount(0);

  await page.getByRole('button', { name: 'Trang trước' }).click();
  await expect(page.getByText('Trang 1 / 2')).toBeVisible();
  await expect(iframe).toHaveAttribute('src', /^blob:.*#page=1$/);
  await expect(page.getByRole('button', { name: 'Vùng đánh dấu glucose' })).toBeVisible();

  await page.getByLabel('Giá trị glucose').fill('6');
  await page.getByRole('button', { name: 'Chấp nhận và lưu hồ sơ' }).click();
  await expect(page.locator('p').getByText('Đã chấp nhận', { exact: true })).toBeVisible();
});
