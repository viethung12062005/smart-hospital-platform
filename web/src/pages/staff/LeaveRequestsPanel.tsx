import { Alert, Button, Group, Modal, Select, Stack, Text, Textarea } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import type { Practitioner } from '@medplum/fhirtypes';
import { IconAlertTriangle, IconCheck, IconInfoCircle, IconSend, IconX } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useState, type FormEvent } from 'react';
import { formatName } from '@/api/fhir';
import {
  cancelLeaveRequest,
  listLeaveRequests,
  reviewLeaveRequest,
  type LeaveRequest,
  type LeaveRequestStatus,
} from '@/api/scheduling';
import { specialtyName } from '@/api/terminology';
import { Card, EmptyState, KpiTile, Loading, ProblemAlert } from '@/components/ui';

const SHIFT_LABEL: Record<string, string> = {
  all: 'Cả ngày',
  morning: 'Ca sáng (< 12:00)',
  afternoon: 'Ca chiều (12:00–17:00)',
  evening: 'Ca tối (≥ 17:00)',
};

const STATUS_META: Record<LeaveRequestStatus, { label: string; chip: string }> = {
  pending: { label: 'Chờ phê duyệt', chip: 'shp-chip--warn' },
  approved: { label: 'Đã phê duyệt', chip: 'shp-chip--teal' },
  rejected: { label: 'Đã từ chối', chip: 'shp-chip--danger' },
  cancelled: { label: 'Đã rút đơn', chip: 'shp-chip--muted' },
};

const ROLE_LABEL: Record<string, string> = {
  admin: 'Quản trị viên',
  nurse: 'ĐD điều phối',
};

function formatDateRange(fromDate: string, toDate: string): string {
  const f = dayjs(fromDate).format('DD/MM/YYYY');
  const t = dayjs(toDate).format('DD/MM/YYYY');
  return fromDate === toDate ? f : `${f} – ${t}`;
}

export function LeaveRequestsPanel(props: {
  readonly canManage: boolean;
  readonly isDoctor: boolean;
  readonly practitioners?: readonly Practitioner[];
  readonly onOpenCreateLeave?: () => void;
}) {
  const { canManage, isDoctor, practitioners = [], onOpenCreateLeave } = props;
  const queryClient = useQueryClient();
  const [statusFilter, setStatusFilter] = useState<string>('all');
  const [doctorFilter, setDoctorFilter] = useState<string | null>(null);
  const [reviewTarget, setReviewTarget] = useState<{
    item: LeaveRequest;
    decision: 'approved' | 'rejected';
  } | null>(null);

  const requests = useQuery({
    queryKey: ['leave-requests', statusFilter, doctorFilter],
    queryFn: () =>
      listLeaveRequests({
        status: statusFilter === 'all' ? undefined : statusFilter,
        practitionerId: canManage && doctorFilter ? doctorFilter : undefined,
      }),
  });

  const doctorNameMap = useMemo(() => {
    const map = new Map<string, string>();
    for (const p of practitioners) {
      if (p.id) map.set(p.id, formatName(p.name));
    }
    return map;
  }, [practitioners]);

  const cancelMut = useMutation({
    mutationFn: (id: string) => cancelLeaveRequest(id),
    onSuccess: () => {
      notifications.show({ color: 'teal', message: 'Đã rút đơn xin nghỉ phép.' });
      void queryClient.invalidateQueries({ queryKey: ['leave-requests'] });
    },
  });

  const rows = requests.data ?? [];
  const pendingCount = rows.filter((r) => r.status === 'pending').length;
  const approvedCount = rows.filter((r) => r.status === 'approved').length;
  const closedCount = rows.filter((r) => r.status === 'rejected' || r.status === 'cancelled').length;
  const totalBlockedSlots = rows.reduce((sum, r) => sum + (r.blockedSlotsCount ?? 0), 0);

  return (
    <Stack gap="md">
      <Alert
        variant="light"
        icon={<IconInfoCircle size={18} />}
        title={
          canManage ? 'Phê duyệt đơn xin nghỉ phép & tự động khóa lịch bác sĩ' : 'Theo dõi đơn xin nghỉ phép của tôi'
        }
      >
        <Group justify="space-between" align="center" wrap="wrap" gap="sm">
          <Text size="sm" style={{ flex: 1, minWidth: 260 }}>
            {canManage ? (
              <>
                Khi bấm <strong>Phê duyệt</strong>, hệ thống tự động chuyển toàn bộ khung giờ còn trống trong ca/ngày
                xin nghỉ của bác sĩ sang trạng thái <strong>Đã chặn</strong>. Các khung giờ đã có bệnh nhân đặt trước
                được giữ nguyên và gắn cảnh báo để Điều dưỡng điều phối chủ động liên hệ dời lịch.
              </>
            ) : (
              <>
                Đơn xin nghỉ phép theo ca hoặc nhiều ngày cần gửi <strong>trước ít nhất 1 ngày</strong>. Ngay khi Điều
                dưỡng điều phối hoặc Quản trị viên phê duyệt, các khung giờ trống trong ca nghỉ sẽ tự động được khóa.
              </>
            )}
          </Text>
          {isDoctor && onOpenCreateLeave && (
            <Button size="xs" leftSection={<IconSend size={14} />} onClick={onOpenCreateLeave}>
              Gửi đơn xin nghỉ phép
            </Button>
          )}
        </Group>
      </Alert>

      <div className="shp-kpis">
        <KpiTile value={pendingCount} label="Chờ phê duyệt" />
        <KpiTile value={approvedCount} label="Đã phê duyệt" />
        <KpiTile value={closedCount} label="Từ chối / Đã rút" />
        <KpiTile value={totalBlockedSlots} label="Slot nghỉ đã tự động khóa" />
      </div>

      <Group justify="space-between" align="flex-end" wrap="wrap" gap="sm">
        <Group gap="sm" align="flex-end" wrap="wrap">
          <Select
            size="sm"
            w={200}
            label="Trạng thái đơn"
            allowDeselect={false}
            value={statusFilter}
            onChange={(v) => setStatusFilter(v ?? 'all')}
            data={[
              { value: 'all', label: 'Tất cả trạng thái' },
              { value: 'pending', label: 'Chờ phê duyệt' },
              { value: 'approved', label: 'Đã phê duyệt' },
              { value: 'rejected', label: 'Đã từ chối' },
              { value: 'cancelled', label: 'Đã rút đơn' },
            ]}
          />
          {canManage && practitioners.length > 0 && (
            <Select
              size="sm"
              w={240}
              label="Lọc theo bác sĩ"
              placeholder="Tất cả bác sĩ"
              searchable
              clearable
              value={doctorFilter}
              onChange={setDoctorFilter}
              data={practitioners
                .filter((p): p is Practitioner & { id: string } => Boolean(p.id))
                .map((p) => ({ value: p.id, label: formatName(p.name) }))}
            />
          )}
        </Group>
        {isDoctor && onOpenCreateLeave && (
          <Button leftSection={<IconSend size={16} />} onClick={onOpenCreateLeave}>
            Gửi đơn xin nghỉ phép
          </Button>
        )}
      </Group>

      <ProblemAlert error={requests.error ?? cancelMut.error} />

      <Card
        title={canManage ? 'Danh sách đơn xin nghỉ phép bác sĩ' : 'Đơn xin nghỉ phép của tôi'}
        count={rows.length}
        flush
      >
        {requests.isLoading ? (
          <Loading />
        ) : rows.length === 0 ? (
          <EmptyState title="Chưa có đơn xin nghỉ phép nào trong bộ lọc này" />
        ) : (
          <div style={{ overflowX: 'auto' }}>
            <table className="shp-tbl">
              <thead>
                <tr>
                  {canManage && <th>Bác sĩ & Chuyên khoa</th>}
                  <th>Thời gian nghỉ</th>
                  <th>Lý do xin nghỉ</th>
                  <th>Ảnh hưởng lịch khám</th>
                  <th>Trạng thái & Phản hồi</th>
                  <th>Thao tác</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((item) => {
                  const docLabel =
                    item.practitionerDisplay ||
                    doctorNameMap.get(item.practitionerId) ||
                    `BS. ${item.practitionerId.slice(0, 8)}`;
                  const st = STATUS_META[item.status];
                  const dateLabel = formatDateRange(item.fromDate, item.toDate);
                  return (
                    <tr key={item.id}>
                      {canManage && (
                        <td>
                          <div style={{ fontWeight: 600 }}>{docLabel}</div>
                          <Text size="xs" c="dimmed">
                            {specialtyName(item.specialty)}
                          </Text>
                        </td>
                      )}
                      <td>
                        <div style={{ fontWeight: 600 }}>{dateLabel}</div>
                        <Text size="xs" c="dimmed">
                          {SHIFT_LABEL[item.shift] ?? item.shift}
                        </Text>
                      </td>
                      <td style={{ maxWidth: 280 }}>
                        <Text size="sm">{item.reason}</Text>
                        <Text size="xs" c="dimmed">
                          Gửi lúc {dayjs(item.createdAt).format('HH:mm DD/MM/YYYY')}
                        </Text>
                      </td>
                      <td>
                        <Stack gap={4}>
                          {item.status === 'approved' ? (
                            <span className="shp-chip shp-chip--teal">Đã khóa {item.blockedSlotsCount} slot</span>
                          ) : (
                            <span className="shp-chip shp-chip--muted">{item.freeSlotsCount} slot trống sẽ khóa</span>
                          )}
                          {item.bookedConflictCount > 0 && (
                            <span className="shp-chip shp-chip--warn">{item.bookedConflictCount} lịch hẹn cần dời</span>
                          )}
                        </Stack>
                      </td>
                      <td style={{ maxWidth: 250 }}>
                        <span className={`shp-chip ${st.chip}`}>{st.label}</span>
                        {item.reviewedAt && (
                          <Text size="xs" c="dimmed" mt={4}>
                            {ROLE_LABEL[item.reviewedByRole ?? ''] ?? 'Người duyệt'} ·{' '}
                            {dayjs(item.reviewedAt).format('HH:mm DD/MM')}
                          </Text>
                        )}
                        {item.reviewNote && (
                          <Text size="xs" mt={2}>
                            Ghi chú: {item.reviewNote}
                          </Text>
                        )}
                      </td>
                      <td>
                        {item.status === 'pending' ? (
                          <Group gap={6} wrap="nowrap">
                            {canManage && (
                              <>
                                <Button
                                  size="xs"
                                  leftSection={<IconCheck size={14} />}
                                  aria-label={`Phê duyệt đơn nghỉ của ${docLabel} (${dateLabel})`}
                                  onClick={() => setReviewTarget({ item, decision: 'approved' })}
                                >
                                  Phê duyệt
                                </Button>
                                <Button
                                  size="xs"
                                  color="red"
                                  variant="light"
                                  leftSection={<IconX size={14} />}
                                  aria-label={`Từ chối đơn nghỉ của ${docLabel} (${dateLabel})`}
                                  onClick={() => setReviewTarget({ item, decision: 'rejected' })}
                                >
                                  Từ chối
                                </Button>
                              </>
                            )}
                            {isDoctor && (
                              <Button
                                size="xs"
                                variant="default"
                                loading={cancelMut.isPending}
                                aria-label={`Rút đơn xin nghỉ ngày ${dateLabel}`}
                                onClick={() => cancelMut.mutate(item.id)}
                              >
                                Rút đơn
                              </Button>
                            )}
                          </Group>
                        ) : (
                          <Text size="xs" c="dimmed">
                            Đã hoàn tất
                          </Text>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      {reviewTarget && (
        <ReviewLeaveModal
          item={reviewTarget.item}
          decision={reviewTarget.decision}
          doctorLabel={
            reviewTarget.item.practitionerDisplay ||
            doctorNameMap.get(reviewTarget.item.practitionerId) ||
            reviewTarget.item.practitionerId
          }
          onClose={() => setReviewTarget(null)}
        />
      )}
    </Stack>
  );
}

function ReviewLeaveModal(props: {
  readonly item: LeaveRequest;
  readonly decision: 'approved' | 'rejected';
  readonly doctorLabel: string;
  readonly onClose: () => void;
}) {
  const { item, decision, doctorLabel, onClose } = props;
  const queryClient = useQueryClient();
  const [note, setNote] = useState('');
  const [submitted, setSubmitted] = useState(false);

  const isApprove = decision === 'approved';
  const trimmed = note.trim();
  const noteInvalid = (!isApprove && trimmed.length < 1) || trimmed.length > 300;

  const mut = useMutation({
    mutationFn: () =>
      reviewLeaveRequest(item.id, {
        decision,
        note: trimmed || undefined,
      }),
    onSuccess: (updated) => {
      notifications.show({
        color: 'teal',
        message: isApprove
          ? `Đã phê duyệt đơn nghỉ và tự động khóa ${updated.blockedSlotsCount} khung giờ trống.`
          : 'Đã từ chối đơn xin nghỉ phép.',
      });
      void queryClient.invalidateQueries({ queryKey: ['leave-requests'] });
      void queryClient.invalidateQueries({ queryKey: ['schedule'] });
      onClose();
    },
  });

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault();
    setSubmitted(true);
    if (noteInvalid) return;
    mut.mutate();
  };

  return (
    <Modal
      opened
      onClose={onClose}
      centered
      title={<Text fw={700}>{isApprove ? 'Xác nhận phê duyệt đơn xin nghỉ phép' : 'Từ chối đơn xin nghỉ phép'}</Text>}
    >
      <form noValidate onSubmit={handleSubmit}>
        <Stack gap="sm">
          <ProblemAlert error={mut.error} />

          <Stack
            gap={4}
            p="sm"
            style={{
              backgroundColor: 'var(--shp-bg)',
              border: '1px solid var(--shp-hair)',
              borderRadius: 8,
            }}
          >
            <Text size="sm" fw={600}>
              {doctorLabel} · {specialtyName(item.specialty)}
            </Text>
            <Text size="sm">
              Thời gian: <strong>{formatDateRange(item.fromDate, item.toDate)}</strong> (
              {SHIFT_LABEL[item.shift] ?? item.shift})
            </Text>
            <Text size="sm">Lý do: {item.reason}</Text>
          </Stack>

          {isApprove ? (
            <Alert variant="light" icon={<IconCheck size={16} />} title="Tác động tự động lên lịch khám">
              Hệ thống sẽ khóa ngay <strong>{item.freeSlotsCount} khung giờ trống</strong> của bác sĩ sang trạng thái{' '}
              <strong>Đã chặn</strong>.
              {item.bookedConflictCount > 0 &&
                ` Có ${item.bookedConflictCount} lịch hẹn đã đặt trước sẽ được giữ nguyên để điều dưỡng chủ động dời lịch.`}
            </Alert>
          ) : (
            <Alert color="orange" variant="light" icon={<IconAlertTriangle size={16} />} title="Yêu cầu nêu rõ lý do">
              Vui lòng ghi rõ lý do chưa thể bố trí nghỉ (ví dụ: trùng lịch trực chuyên khoa) để bác sĩ nắm thông tin.
            </Alert>
          )}

          <Textarea
            label={isApprove ? 'Ghi chú phê duyệt (không bắt buộc)' : 'Lý do từ chối (bắt buộc)'}
            placeholder={
              isApprove
                ? 'Ví dụ: Đã bố trí BS trực thay ca chiều'
                : 'Ví dụ: Khoa Tim mạch đang thiếu bác sĩ ca chiều, đề nghị dời sang tuần sau'
            }
            value={note}
            onChange={(e) => setNote(e.currentTarget.value)}
            error={
              submitted && noteInvalid
                ? isApprove
                  ? 'Ghi chú tối đa 300 ký tự.'
                  : 'Vui lòng nhập lý do từ chối (1–300 ký tự).'
                : undefined
            }
            autosize
            minRows={2}
          />

          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={onClose} disabled={mut.isPending}>
              Hủy
            </Button>
            <Button type="submit" color={isApprove ? undefined : 'red'} loading={mut.isPending}>
              {isApprove ? 'Xác nhận phê duyệt & khóa lịch' : 'Xác nhận từ chối'}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
