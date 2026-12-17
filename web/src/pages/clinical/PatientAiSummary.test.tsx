import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';

import { resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

const URL = '/api/v1/ai/patients/:id/summary';

const TITLE = 'Tóm tắt hồ sơ bằng AI';
const AI_LABEL = 'Do AI tạo, cần bác sĩ kiểm tra';
const FALLBACK_LABEL = 'Danh sách có cấu trúc từ hồ sơ (không qua AI)';

const RESULT = {
  generatedAt: '2026-12-17T08:00:00Z',
  label: AI_LABEL,
  sections: {
    chronicConditions: [
      {
        text: 'Bệnh nền: tăng huyết áp',
        sources: ['Condition/c-test'],
      },
    ],
    allergies: [],
    recentVisits: [
      {
        text: 'Lần khám tim mạch gần nhất',
        sources: ['Encounter/e-001'],
      },
    ],
    abnormalResults: [],
  },
};

beforeEach(() => {
  resetMockDb();
});

async function summaryCard() {
  const heading = await screen.findByRole('heading', {
    name: TITLE,
  });

  return within(heading.closest('section') as HTMLElement);
}

describe('WEB-32 patient AI summary', () => {
  it('shows the AI-generated label and requires doctor review', async () => {
    const user = userEvent.setup();

    server.use(http.post(URL, () => HttpResponse.json(RESULT)));

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    expect(await card.findByText(AI_LABEL)).toBeInTheDocument();

    expect(card.getByText('Bệnh nền: tăng huyết áp')).toBeInTheDocument();

    expect(card.getByText('Đối chiếu nội dung với các bản ghi gốc trước khi sử dụng.')).toBeInTheDocument();
  });

  it('renders clickable encounter sources', async () => {
    const user = userEvent.setup();

    server.use(http.post(URL, () => HttpResponse.json(RESULT)));

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    expect(
      await card.findByRole('link', {
        name: 'Encounter/e-001',
      }),
    ).toHaveAttribute('href', '/encounters/e-001');
  });

  it('opens the original clinical source record', async () => {
    const user = userEvent.setup();

    const condition = {
      resourceType: 'Condition',
      id: 'c-test',
      subject: {
        reference: 'Patient/p-002',
      },
      code: {
        text: 'Tăng huyết áp từ bản ghi gốc',
      },
    };

    server.use(
      http.post(URL, () => HttpResponse.json(RESULT)),

      http.get('/fhir/Condition/c-test', () => HttpResponse.json(condition)),

      http.get('/fhir/Condition', () =>
        HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          entry: [{ resource: condition }],
        }),
      ),
    );

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    await user.click(
      await card.findByRole('button', {
        name: 'Condition/c-test',
      }),
    );

    const dialog = await screen.findByRole('dialog');

    expect(await within(dialog).findByText('Tăng huyết áp từ bản ghi gốc')).toBeInTheDocument();
  });

  it('shows structured timeline when all LLMs fail', async () => {
    const user = userEvent.setup();

    server.use(
      http.post(URL, () =>
        HttpResponse.json({
          ...RESULT,
          mode: 'structured-timeline',
        }),
      ),
    );

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    expect(await card.findByText(FALLBACK_LABEL)).toBeInTheDocument();

    expect(card.getByText('Bệnh nền: tăng huyết áp')).toBeInTheDocument();

    expect(card.queryByText(AI_LABEL)).not.toBeInTheDocument();

    expect(card.getByRole('link', { name: 'Encounter/e-001' })).toBeInTheDocument();
  });

  it('drops statements without valid source references', async () => {
    const user = userEvent.setup();

    server.use(
      http.post(URL, () =>
        HttpResponse.json({
          ...RESULT,
          sections: {
            ...RESULT.sections,
            chronicConditions: [
              {
                text: 'Unsupported statement',
                sources: [],
              },
              {
                text: 'Invalid external source',
                sources: ['https://example.com/record'],
              },
              ...RESULT.sections.chronicConditions,
            ],
          },
        }),
      ),
    );

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    await card.findByText(AI_LABEL);

    expect(card.queryByText('Unsupported statement')).not.toBeInTheDocument();

    expect(card.queryByText('Invalid external source')).not.toBeInTheDocument();

    expect(card.getByText('Bệnh nền: tăng huyết áp')).toBeInTheDocument();
  });

  it('does not request AI4 before the doctor clicks generate', async () => {
    let calls = 0;

    server.use(
      http.post(URL, () => {
        calls++;
        return HttpResponse.json(RESULT);
      }),
    );

    renderApp('/patients/p-002', 'doctor');

    await summaryCard();

    expect(calls).toBe(0);
  });

  it('does not request AI4 for a patient without care permission', async () => {
    let calls = 0;

    server.use(
      http.post(URL, () => {
        calls++;
        return HttpResponse.json(RESULT);
      }),
    );

    renderApp('/patients/p-003', 'doctor');

    await screen.findByText('Bạn không điều trị bệnh nhân này');

    expect(screen.queryByRole('heading', { name: TITLE })).not.toBeInTheDocument();

    expect(calls).toBe(0);
  });

  it('displays permission errors without showing a summary', async () => {
    const user = userEvent.setup();

    server.use(
      http.post(URL, () =>
        HttpResponse.json(
          {
            code: 'no-care-relationship',
            detail: 'Không có quyền tạo tóm tắt',
          },
          { status: 403 },
        ),
      ),
    );

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    expect(await card.findByText('Không có quyền tạo tóm tắt')).toBeInTheDocument();

    expect(card.queryByText(AI_LABEL)).not.toBeInTheDocument();
  });
});
