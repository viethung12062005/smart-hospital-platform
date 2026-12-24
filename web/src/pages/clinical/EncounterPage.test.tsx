import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it } from 'vitest';
import { CLINICAL_NOTE_URL } from '@/api/clinical';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { renderApp } from '@/test/render';

beforeEach(() => {
  resetMockDb();
});

const encounter = (id: string) => mockDb().encounters.find((e) => e.id === id);

describe('encounter screen (WEB-22: C11, C13, C16)', () => {
  it('the appointment doctor starts an arrived visit', async () => {
    const user = userEvent.setup();
    renderApp('/encounters/e-006', 'doctor');
    await user.click(await screen.findByRole('button', { name: 'Bắt đầu khám' }));
    await waitFor(() => expect(encounter('e-006')?.status).toBe('in-progress'));
    expect(await screen.findByText('Đang khám')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Bắt đầu khám' })).not.toBeInTheDocument();
  });

  it('only the attending doctor is offered to start the visit', async () => {
    renderApp('/encounters/e-006', 'nurse');
    await screen.findByText('Đã đến');
    expect(screen.queryByRole('button', { name: 'Bắt đầu khám' })).not.toBeInTheDocument();
  });

  it('the doctor records the visit reason and the history (If-Match on the shown version)', async () => {
    const user = userEvent.setup();
    renderApp('/encounters/e-002', 'doctor');
    const history = await screen.findByLabelText('Bệnh sử, khám lâm sàng');
    await user.type(history, 'Hồi hộp 3 ngày nay, không sốt.');
    const card = history.closest('section') as HTMLElement;
    await user.click(within(card).getByRole('button', { name: 'Lưu' }));

    expect(await screen.findByText('Đã lưu lý do khám và bệnh sử.')).toBeInTheDocument();
    const saved = encounter('e-002');
    expect(saved?.extension?.find((x) => x.url === CLINICAL_NOTE_URL)?.valueMarkdown).toBe(
      'Hồi hộp 3 ngày nay, không sốt.',
    );
    expect(saved?.reasonCode?.[0]?.text).toBe('Hồi hộp, khó thở');
    expect(saved?.meta?.versionId).toBe('2');

    // a second save uses the new version (no 412)
    await user.type(history, ' Mạch nhanh.');
    await user.click(within(card).getByRole('button', { name: 'Lưu' }));
    await waitFor(() => expect(encounter('e-002')?.meta?.versionId).toBe('3'));
  });

  it('a nurse records vital signs; a refused value is shown under its own field', async () => {
    const user = userEvent.setup();
    renderApp('/encounters/e-002', 'nurse');
    await user.type(await screen.findByLabelText('Nhiệt độ (°C)'), '50');
    await user.type(screen.getByLabelText('Nhịp tim (lần/phút)'), '88');
    await user.click(screen.getByRole('button', { name: 'Lưu sinh hiệu' }));

    // the heart rate is saved and listed; the temperature is refused under its field and kept for correction
    expect(await screen.findByText('Đã lưu 1 chỉ số sinh hiệu.')).toBeInTheDocument();
    const temperature = screen.getByLabelText('Nhiệt độ (°C)');
    expect(temperature).toHaveValue('50');
    expect(temperature).toHaveAttribute('aria-invalid', 'true');
    expect(temperature).toHaveAccessibleDescription('Giá trị ngoài khoảng hợp lý, hãy kiểm tra lại.');
    expect(screen.getByLabelText('Nhịp tim (lần/phút)')).not.toHaveAttribute('aria-invalid', 'true');
    expect(screen.getByLabelText('Nhịp tim (lần/phút)')).toHaveValue('');
    const table = await screen.findByRole('table');
    expect(within(table).getByText('Nhịp tim')).toBeInTheDocument();
    expect(within(table).getByText(/88/)).toBeInTheDocument();

    // correcting the value clears the message and saves it
    await user.clear(temperature);
    await user.type(temperature, '38.5');
    expect(temperature).not.toHaveAttribute('aria-invalid', 'true');
    await user.click(screen.getByRole('button', { name: 'Lưu sinh hiệu' }));
    await waitFor(() =>
      expect(
        mockDb().observations.some(
          (o) => o.encounter?.reference === 'Encounter/e-002' && o.valueQuantity?.value === 38.5,
        ),
      ).toBe(true),
    );
  });

  it('blood pressure is one Observation with both components, and needs both numbers', async () => {
    const user = userEvent.setup();
    renderApp('/encounters/e-002', 'nurse');
    const systolic = await screen.findByLabelText('Huyết áp tâm thu (mmHg)');
    await user.type(systolic, '128');
    await user.click(screen.getByRole('button', { name: 'Lưu sinh hiệu' }));
    expect(systolic).toHaveAttribute('aria-invalid', 'true');
    expect(systolic).toHaveAccessibleDescription('Nhập cả huyết áp tâm thu và tâm trương.');

    await user.type(screen.getByLabelText('Huyết áp tâm trương (mmHg)'), '82');
    await user.click(screen.getByRole('button', { name: 'Lưu sinh hiệu' }));
    const table = await screen.findByRole('table');
    expect(within(table).getByText('128/82 mmHg')).toBeInTheDocument();
    const bp = mockDb().observations.find((o) => o.code?.coding?.[0]?.code === '85354-9');
    expect(bp?.component?.map((c) => c.valueQuantity?.value)).toEqual([128, 82]);
  });

  it('a nurse sees the history read-only', async () => {
    renderApp('/encounters/e-002', 'nurse');
    expect(await screen.findByLabelText('Bệnh sử, khám lâm sàng')).toHaveAttribute('readonly');
    const card = screen.getByLabelText('Bệnh sử, khám lâm sàng').closest('section') as HTMLElement;
    expect(within(card).queryByRole('button', { name: 'Lưu' })).not.toBeInTheDocument();
  });

  it('a finished visit can no longer be edited', async () => {
    renderApp('/encounters/e-001', 'doctor');
    expect(await screen.findByText('Lần khám đã kết thúc: nội dung không sửa được nữa.')).toBeInTheDocument();
    expect(screen.getByLabelText('Bệnh sử, khám lâm sàng')).toHaveAttribute('readonly');
    expect(screen.queryByRole('button', { name: 'Lưu' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Lưu sinh hiệu' })).not.toBeInTheDocument();
  });

  it('the encounter list opens the visit and scopes a doctor to their own encounters only', async () => {
    const user = userEvent.setup();
    renderApp('/encounters', 'doctor');
    const row = (await screen.findByText('Đau đầu kéo dài')).closest('tr') as HTMLElement;
    // e-004 ('Khám sức khỏe định kỳ') belongs to pr-003, not pr-001: must not clutter pr-001's encounter list
    expect(screen.queryByText('Khám sức khỏe định kỳ')).not.toBeInTheDocument();
    await user.click(within(row).getByRole('link', { name: /\d/ }));
    expect(await screen.findByRole('button', { name: 'Bắt đầu khám' })).toBeInTheDocument();
  });
});
