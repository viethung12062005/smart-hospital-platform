import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { ADDENDUM_URL, CLINICAL_NOTE_URL } from '@/api/clinical';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

beforeEach(() => {
  resetMockDb();
});

const encounter = (id: string) => mockDb().encounters.find((e) => e.id === id);

async function addDiagnosis(user: ReturnType<typeof userEvent.setup>, search: string, option: RegExp) {
  await user.type(await screen.findByRole('textbox', { name: 'Mã ICD-10' }), search);
  await user.click(await screen.findByRole('option', { name: option }));
  await user.click(screen.getByRole('button', { name: 'Thêm chẩn đoán' }));
}

describe('diagnosis, allergy, finish and addendum (WEB-23: C14, C15, C17, C18)', () => {
  it('finishing is blocked until the visit has a diagnosis, then the visit ends', async () => {
    const user = userEvent.setup();
    renderApp('/encounters/e-002', 'doctor');
    const finish = await screen.findByRole('button', { name: 'Kết thúc khám' });
    expect(finish).toBeDisabled();
    expect(screen.getAllByText('Cần ít nhất một chẩn đoán của lần khám trước khi kết thúc.').length).toBeGreaterThan(0);

    await addDiagnosis(user, 'I10', /^I10 ·/);
    const list = await screen.findByRole('list', { name: 'Chẩn đoán' });
    expect(await within(list).findByText(/^I10 ·/)).toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole('button', { name: 'Kết thúc khám' })).toBeEnabled());

    await user.click(screen.getByRole('button', { name: 'Kết thúc khám' }));
    await waitFor(() => expect(encounter('e-002')?.status).toBe('finished'));
    expect(await screen.findByText('Lần khám đã kết thúc: nội dung không sửa được nữa.')).toBeInTheDocument();
    const created = mockDb().conditions.find((c) => c.encounter?.reference === 'Encounter/e-002');
    expect(created?.category?.[0]?.coding?.[0]?.code).toBe('encounter-diagnosis');
    expect(created?.code?.coding?.[0]).toMatchObject({ system: 'http://hl7.org/fhir/sid/icd-10', code: 'I10' });
  });

  it('a diagnosis marked as entered in error no longer counts, so finishing is blocked again', async () => {
    const user = userEvent.setup();
    renderApp('/encounters/e-002', 'doctor');
    await addDiagnosis(user, 'I48', /^I48/);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Kết thúc khám' })).toBeEnabled());

    await user.click(await screen.findByRole('button', { name: 'Đánh dấu ghi nhầm' }));
    expect(await screen.findByText('Ghi nhầm')).toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole('button', { name: 'Kết thúc khám' })).toBeDisabled());
    const c = mockDb().conditions.find((x) => x.encounter?.reference === 'Encounter/e-002');
    expect(c?.verificationStatus?.coding?.[0]?.code).toBe('entered-in-error');
  });

  it("an underlying condition is not the visit's diagnosis and can also be marked entered-in-error", async () => {
    const user = userEvent.setup();
    renderApp('/encounters/e-002', 'doctor');
    await user.click(await screen.findByRole('radio', { name: 'Bệnh nền' }));
    await addDiagnosis(user, 'E11.9', /^E11\.9 ·/);
    await waitFor(() =>
      expect(mockDb().conditions.filter((c) => c.subject?.reference === 'Patient/p-004')).toHaveLength(2),
    );
    expect(screen.getByRole('button', { name: 'Kết thúc khám' })).toBeDisabled();

    const retractBtns = await screen.findAllByRole('button', { name: 'Ghi nhầm bệnh nền' });
    await user.click(retractBtns[retractBtns.length - 1]!);
    expect(await screen.findByText('Ghi nhầm')).toBeInTheDocument();
  });

  it("the server's refusal of finish (422 diagnosis-required) is shown", async () => {
    // the screen believes a diagnosis exists, the server does not
    server.use(
      http.get('/fhir/Condition', () =>
        HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          entry: [
            {
              resource: {
                resourceType: 'Condition',
                id: 'c-ghost',
                subject: { reference: 'Patient/p-004' },
                encounter: { reference: 'Encounter/e-002' },
                category: [{ coding: [{ code: 'encounter-diagnosis' }] }],
                code: { coding: [{ code: 'I48', display: 'Atrial fibrillation' }] },
              },
            },
          ],
        }),
      ),
    );
    const user = userEvent.setup();
    renderApp('/encounters/e-002', 'doctor');
    const finish = await screen.findByRole('button', { name: 'Kết thúc khám' });
    await waitFor(() => expect(finish).toBeEnabled());
    await user.click(finish);
    expect(await screen.findByText('Cần ít nhất một chẩn đoán của lần khám trước khi kết thúc.')).toBeInTheDocument();
    expect(encounter('e-002')?.status).toBe('in-progress');
  });

  it('a nurse records an allergy but cannot record a diagnosis or finish', async () => {
    const user = userEvent.setup();
    renderApp('/encounters/e-002', 'nurse');
    await user.type(await screen.findByLabelText('Chất gây dị ứng'), 'Ibuprofen');
    await user.type(screen.getByLabelText('Biểu hiện'), 'Nổi mề đay');
    await user.click(screen.getByRole('button', { name: 'Thêm dị ứng' }));
    const list = await screen.findByRole('list', { name: 'Dị ứng' });
    expect(await within(list).findByText('Ibuprofen')).toBeInTheDocument();
    expect(within(list).getByText('Nổi mề đay')).toBeInTheDocument();

    expect(screen.queryByLabelText('Mã ICD-10')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Kết thúc khám' })).not.toBeInTheDocument();
  });

  it('after the visit the doctor adds an addendum and the original stays as it was', async () => {
    const before = encounter('e-001');
    before!.extension = [{ url: CLINICAL_NOTE_URL, valueMarkdown: 'Bệnh sử ban đầu.' }];
    const user = userEvent.setup();
    renderApp('/encounters/e-001', 'doctor');
    expect(await screen.findByText('Chưa có ghi chú bổ sung.')).toBeInTheDocument();
    await user.type(screen.getByLabelText('Nội dung bổ sung'), 'Kết quả xét nghiệm đã có, bình thường.');
    await user.click(screen.getByRole('button', { name: 'Thêm ghi chú bổ sung' }));

    const list = await screen.findByRole('list', { name: 'Ghi chú bổ sung' });
    expect(await within(list).findByText('Kết quả xét nghiệm đã có, bình thường.')).toBeInTheDocument();
    const after = encounter('e-001');
    expect(after?.extension?.find((x) => x.url === CLINICAL_NOTE_URL)?.valueMarkdown).toBe('Bệnh sử ban đầu.');
    expect(after?.extension?.filter((x) => x.url === ADDENDUM_URL)).toHaveLength(1);
    expect(after?.status).toBe('finished');
  });

  it('a nurse reads the addenda but cannot add one', async () => {
    renderApp('/encounters/e-001', 'nurse');
    expect(await screen.findByText('Chưa có ghi chú bổ sung.')).toBeInTheDocument();
    expect(screen.queryByLabelText('Nội dung bổ sung')).not.toBeInTheDocument();
  });
});
