import { Alert, Button, Group, Modal, Radio, Stack, Text, Textarea } from '@mantine/core';
import { IconInfoCircle } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import {
  listBreakGlassReviews,
  reviewBreakGlass,
  type BreakGlassDecision,
  type PendingBreakGlassReview,
} from '@/api/audit';
import { ApiError } from '@/api/client';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, Loading, ProblemAlert } from '@/components/ui';
import { AUDIT_REVIEW_NOTE_MAX_LENGTH, auditPermissions, validReviewNote } from './auditValidation';

function formatDateTime(value: string): string {
  return new Intl.DateTimeFormat('vi-VN', {
    timeZone: 'Asia/Ho_Chi_Minh',
    dateStyle: 'short',
    timeStyle: 'medium',
  }).format(new Date(value));
}

/** A5/A6: pending emergency sessions and versioned DPO review. */
export function BreakGlassReviewPanel() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const queryClient = useQueryClient();

  const permissions = auditPermissions(user?.roles ?? []);

  const [selected, setSelected] = useState<PendingBreakGlassReview>();

  const [decision, setDecision] = useState<BreakGlassDecision | null>(null);

  const [note, setNote] = useState('');
  const [attempted, setAttempted] = useState(false);
  const [success, setSuccess] = useState(false);

  const queryKey = ['audit', 'break-glass', user?.sub, permissions.canSeeReason] as const;

  const sessions = useQuery({
    queryKey,
    queryFn: ({ signal }) => listBreakGlassReviews(100, signal),
    enabled: permissions.canAccess,
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });

  const review = useMutation({
    mutationFn: ({
      session,
      result,
      reviewNote,
    }: {
      session: PendingBreakGlassReview;
      result: BreakGlassDecision;
      reviewNote: string;
    }) =>
      reviewBreakGlass(session, {
        decision: result,
        note: reviewNote,
      }),

    onSuccess: async (result) => {
      queryClient.setQueryData<readonly PendingBreakGlassReview[]>(queryKey, (current) =>
        current?.filter((item) => item.id !== result.id),
      );

      setSelected(undefined);
      setDecision(null);
      setNote('');
      setAttempted(false);
      setSuccess(true);

      await queryClient.invalidateQueries({
        queryKey,
      });
    },

    onError: async (error) => {
      if (error instanceof ApiError && (error.status === 409 || error.status === 412)) {
        setSelected(undefined);
        setDecision(null);
        setNote('');
        setAttempted(false);

        await queryClient.invalidateQueries({
          queryKey,
        });
      }
    },

    retry: false,
  });

  const openReview = (session: PendingBreakGlassReview) => {
    if (!permissions.canReview || !session.reason || sessions.isError || review.isPending) {
      return;
    }

    review.reset();
    setSelected(session);
    setDecision(null);
    setNote('');
    setAttempted(false);
    setSuccess(false);
  };

  const closeReview = () => {
    if (review.isPending) return;

    setSelected(undefined);
    setDecision(null);
    setNote('');
    setAttempted(false);
    review.reset();
  };

  const submit = (event: FormEvent) => {
    event.preventDefault();
    setAttempted(true);

    if (
      !permissions.canReview ||
      !selected ||
      !decision ||
      !validReviewNote(note) ||
      review.isPending ||
      sessions.isError
    ) {
      return;
    }

    review.mutate({
      session: selected,
      result: decision,
      reviewNote: note.trim(),
    });
  };

  if (!permissions.canAccess) return null;

  const rows = sessions.data ?? [];

  return (
    <Stack gap="md">
      {!permissions.canReview && (
        <Alert color="blue" variant="light" icon={<IconInfoCircle size={18} />}>
          Chế độ giám sát vận hành (Quản trị viên): Lý do lâm sàng chi tiết và thao tác đánh giá hậu kiểm chỉ dành riêng
          cho Cán bộ bảo vệ dữ liệu (DPO) nhằm bảo mật dữ liệu y tế theo nguyên tắc tách biệt nhiệm vụ.
        </Alert>
      )}

      {!selected && <ProblemAlert error={review.error} />}

      {success && (
        <Text size="sm" c="teal" role="status">
          {t('audit.reviewSuccess')}
        </Text>
      )}

      <Card
        title={t('audit.pendingReviews')}
        count={rows.length}
        actions={
          <Button
            size="xs"
            variant="default"
            loading={sessions.isFetching}
            disabled={review.isPending}
            onClick={() => void sessions.refetch()}
          >
            {t('audit.refresh')}
          </Button>
        }
      >
        <ProblemAlert error={sessions.error} />

        {sessions.isLoading ? (
          <Loading />
        ) : sessions.isError ? null : rows.length === 0 ? (
          <EmptyState title={t('audit.noPendingReviews')} />
        ) : (
          <div style={{ overflowX: 'auto' }}>
            <table className="shp-tbl">
              <thead>
                <tr>
                  <th>{t('audit.occurredAt')}</th>
                  <th>{t('audit.actor')}</th>
                  <th>{t('audit.patientId')}</th>
                  <th>{t('audit.reviewStatus')}</th>

                  {permissions.canSeeReason && <th>{t('audit.reason')}</th>}

                  {permissions.canReview && <th>{t('audit.review')}</th>}
                </tr>
              </thead>

              <tbody>
                {rows.map((session) => (
                  <tr key={session.id}>
                    <td>{formatDateTime(session.occurredAt)}</td>

                    <td>
                      {session.actorSubject ?? '-'}
                      {session.practitionerRef && (
                        <Text size="xs" c="dimmed">
                          {session.practitionerRef}
                        </Text>
                      )}
                    </td>

                    <td>{session.patientId ?? '-'}</td>

                    <td>
                      <Text size="sm" c="orange">
                        {t('audit.pendingReview')}
                      </Text>
                    </td>

                    {permissions.canSeeReason && <td>{session.reason ?? '-'}</td>}

                    {permissions.canReview && (
                      <td>
                        <Button
                          size="xs"
                          disabled={!session.reason || review.isPending || sessions.isFetching}
                          onClick={() => openReview(session)}
                        >
                          {t('audit.review')}
                        </Button>
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      {permissions.canReview && (
        <Modal
          opened={!!selected}
          onClose={closeReview}
          title={t('audit.reviewTitle')}
          size="lg"
          closeOnClickOutside={!review.isPending}
          closeOnEscape={!review.isPending}
          withCloseButton={!review.isPending}
        >
          <form onSubmit={submit} noValidate>
            <Stack gap="md">
              <ProblemAlert error={review.error} />

              <Text size="xs" c="dimmed">
                {selected?.id}
              </Text>

              <Text fw={500}>{t('audit.reason')}</Text>

              <Text size="sm" style={{ whiteSpace: 'pre-wrap' }}>
                {selected?.reason ?? '-'}
              </Text>

              <Radio.Group
                label={t('audit.decision')}
                required
                value={decision ?? ''}
                error={attempted && !decision ? t('audit.decisionRequired') : undefined}
                onChange={(value) => setDecision(value as BreakGlassDecision)}
              >
                <Stack gap="xs" mt="xs">
                  <Radio value="justified" label={t('audit.justified')} disabled={review.isPending} />

                  <Radio value="unjustified" label={t('audit.unjustified')} disabled={review.isPending} />
                </Stack>
              </Radio.Group>

              <Textarea
                label={t('audit.reviewNote')}
                value={note}
                required
                minRows={4}
                maxLength={AUDIT_REVIEW_NOTE_MAX_LENGTH}
                disabled={review.isPending}
                error={attempted && !validReviewNote(note) ? t('audit.invalidNote') : undefined}
                onChange={(event) => setNote(event.currentTarget.value)}
              />

              <Text size="xs" c="dimmed">
                {note.length}/{AUDIT_REVIEW_NOTE_MAX_LENGTH}
              </Text>

              <Text size="sm" c="orange">
                {t('audit.reviewIrreversible')}
              </Text>

              <Group justify="flex-end">
                <Button variant="default" disabled={review.isPending} onClick={closeReview}>
                  {t('common.cancel')}
                </Button>

                <Button type="submit" loading={review.isPending}>
                  {t('audit.confirmReview')}
                </Button>
              </Group>
            </Stack>
          </form>
        </Modal>
      )}
    </Stack>
  );
}
