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

  it('explains consent-required refusal clearly while keeping the structured timeline available', async () => {
    const user = userEvent.setup();

    server.use(
      http.post(URL, () =>
        HttpResponse.json(
          {
            type: 'about:blank',
            title: 'Consent required',
            status: 403,
            code: 'consent-required',
            detail: 'Bệnh nhân chưa đồng ý hoặc đã rút lại sự đồng ý xử lý dữ liệu bằng AI.',
          },
          { status: 403 },
        ),
      ),
    );

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();
    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    const alert = await card.findByRole('alert');
    expect(within(alert).getByText('Bệnh nhân chưa đồng ý xử lý dữ liệu bằng AI')).toBeInTheDocument();
    expect(within(alert).getByText(/Bệnh nhân chưa cấp hoặc đã rút lại sự đồng ý/)).toBeInTheDocument();
    expect(alert).not.toHaveTextContent('consent-required');
    expect(card.queryByText(AI_LABEL)).not.toBeInTheDocument();
    // The structured timeline on the patient detail page remains visible
    expect(screen.getByRole('heading', { name: 'Dòng thời gian' })).toBeInTheDocument();
  });

  it('opens the source of an inline numbered citation', async () => {
    const user = userEvent.setup();

    const condition = {
      resourceType: 'Condition',
      id: 'c-test',
      subject: { reference: 'Patient/p-002' },
      code: { text: 'Bản ghi gốc của trích dẫn' },
    };

    server.use(
      http.post(URL, () =>
        HttpResponse.json({
          ...RESULT,
          sections: {
            ...RESULT.sections,
            chronicConditions: [{ text: 'Tăng huyết áp [1], ghi chú [9]', sources: ['Condition/c-test'] }],
          },
        }),
      ),
      http.get('/fhir/Condition/c-test', () => HttpResponse.json(condition)),
    );

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    const marker = await card.findByRole('button', { name: '[1] Condition/c-test' });
    expect(card.queryByRole('button', { name: /^\[9\]/ })).not.toBeInTheDocument();

    marker.focus();
    await user.keyboard('{Enter}');

    const dialog = await screen.findByRole('dialog');

    expect(await within(dialog).findByText('Bản ghi gốc của trích dẫn')).toBeInTheDocument();
  });

  it('shows a structured view from clinical records when AI4 is unavailable', async () => {
    const user = userEvent.setup();

    const bundle = (resources: unknown[]) =>
      HttpResponse.json({
        resourceType: 'Bundle',
        type: 'searchset',
        entry: resources.map((resource) => ({ resource })),
      });

    server.use(
      http.post(URL, () => HttpResponse.json({ code: 'ai-unavailable', detail: 'AI unavailable' }, { status: 503 })),
      http.get('/fhir/Condition', () =>
        bundle([
          {
            resourceType: 'Condition',
            id: 'c-fb',
            subject: { reference: 'Patient/p-002' },
            code: { text: 'Đái tháo đường type 2' },
          },
        ]),
      ),
      http.get('/fhir/AllergyIntolerance', () => bundle([])),
      http.get('/fhir/Observation', () => bundle([])),
      http.get('/fhir/Encounter', () => bundle([])),
    );

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    expect(await card.findByText(FALLBACK_LABEL)).toBeInTheDocument();
    expect(card.getByText('Đái tháo đường type 2')).toBeInTheDocument();
    expect(card.getByRole('button', { name: 'Condition/c-fb' })).toBeInTheDocument();
    expect(card.queryByText('AI unavailable')).not.toBeInTheDocument();
    expect(card.queryByText(AI_LABEL)).not.toBeInTheDocument();
  });

  it('keeps the permission error instead of a structured view on 403', async () => {
    const user = userEvent.setup();
    server.use(
      http.post(URL, () =>
        HttpResponse.json({ code: 'no-care-relationship', detail: 'Không có quyền tạo tóm tắt' }, { status: 403 }),
      ),
    );

    renderApp('/patients/p-002', 'doctor');

    const card = await summaryCard();

    await user.click(card.getByRole('button', { name: 'Tạo tóm tắt' }));

    expect(await card.findByText('Không có quyền tạo tóm tắt')).toBeInTheDocument();
    expect(card.queryByText(FALLBACK_LABEL)).not.toBeInTheDocument();
    expect(card.queryByText(AI_LABEL)).not.toBeInTheDocument();
  });
});
