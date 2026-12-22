import { Alert, Button, Checkbox, Group, Modal, Stack, Text, Textarea, TextInput } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError } from '@/api/client';
import { getPatientWithVersion, revealPatientNationalId, savePatientNationalId } from '@/api/clinical';
import {
  CCCD_REASON_MAX,
  CCCD_REASON_MIN,
  cccdValueOf,
  checkCccdMismatch,
  isValidCccdFormat,
  maskCccd,
} from '@/api/nationalId';
import { Loading, ProblemAlert } from '@/components/ui';

export interface CccdSupplementModalProps {
  readonly patientId: string;
  readonly patientName: string;
  readonly afterCheckIn?: boolean;
  readonly onClose: () => void;
}

/**
 * WEB-28 (US-075 / C5): optional CCCD supplement box shown after nurse check-in or from the queue row.
 * Stored CCCD is always shown masked (`********1234`) until the nurse confirms revealing it (`?reveal=national-id`).
 */
export function CccdSupplementModal(props: CccdSupplementModalProps) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { patientId, patientName, afterCheckIn, onClose } = props;

  const [number, setNumber] = useState('');
  const [consent, setConsent] = useState(false);
  const [reason, setReason] = useState('');
  const [submitted, setSubmitted] = useState(false);
  const [editing, setEditing] = useState(false);
  const [confirmingReveal, setConfirmingReveal] = useState(false);
  const [revealed, setRevealed] = useState<string | undefined>();
  const revealGeneration = useRef(0);

  const record = useQuery({
    queryKey: ['patient-versioned', patientId],
    queryFn: () => getPatientWithVersion(patientId),
  });

  const patient = record.data?.patient;
  const masked = cccdValueOf(patient);
  const mismatch = patient ? checkCccdMismatch(number, patient) : undefined;
  const trimmedReason = reason.trim();
  const formatOk = isValidCccdFormat(number);
  const reasonOk =
    !mismatch?.hasMismatch || (trimmedReason.length >= CCCD_REASON_MIN && trimmedReason.length <= CCCD_REASON_MAX);

  const revealMut = useMutation({
    mutationFn: (_generation: number) => revealPatientNationalId(patientId),
    onSuccess: (val, generation) => {
      if (generation !== revealGeneration.current) return;
      setRevealed(val);
      setConfirmingReveal(false);
    },
  });

  const saveMut = useMutation({
    mutationFn: () =>
      savePatientNationalId(record.data!.patient, record.data!.etag, {
        number: number.trim(),
        consent,
        reason: mismatch?.hasMismatch ? trimmedReason : undefined,
      }),
    onSuccess: (saved) => {
      const m = cccdValueOf(saved.patient) ?? maskCccd(number);
      notifications.show({ color: 'teal', message: t('cccd.saved', { masked: m }) });
      queryClient.setQueryData(['patient-versioned', patientId], saved);
      queryClient.setQueryData(['patient', patientId], saved.patient);
      void queryClient.invalidateQueries({ queryKey: ['patient-versioned', patientId] });
      void queryClient.invalidateQueries({ queryKey: ['patient', patientId] });
      void queryClient.invalidateQueries({ queryKey: ['patient-name', patientId] });
      setNumber('');
      setConsent(false);
      setReason('');
      setSubmitted(false);
      setEditing(false);
      setRevealed(undefined);
      setConfirmingReveal(false);
    },
    onError: (e) => {
      if (e instanceof ApiError && e.status === 412) {
        void queryClient.invalidateQueries({ queryKey: ['patient-versioned', patientId] });
        void queryClient.invalidateQueries({ queryKey: ['patient', patientId] });
      }
    },
  });

  function handleSubmit(e: FormEvent): void {
    e.preventDefault();
    setSubmitted(true);
    if (!record.data || !formatOk || !consent || !reasonOk || saveMut.isPending) return;
    saveMut.mutate();
  }

  const showForm = !masked || editing;
  const dismissLabel = afterCheckIn ? t('cccd.skip') : t('common.close');

  return (
    <Modal opened onClose={onClose} title={t('cccd.title')}>
      <Stack gap="sm">
        <div>
          <Text fw={600}>{patientName}</Text>
          {patient && (
            <Text size="xs" c="dimmed">
              {t(`gender.${patient.gender ?? 'unknown'}`, { defaultValue: t('cccd.unknown') })}
              {patient.birthDate ? ` · ${patient.birthDate.slice(0, 4)}` : ''}
            </Text>
          )}
        </div>

        {afterCheckIn && (
          <Alert color="blue" variant="light">
            {t('cccd.checkInHint')}
          </Alert>
        )}

        <ProblemAlert error={record.error} />

        {record.isLoading ? (
          <Loading />
        ) : (
          patient && (
            <>
              {masked ? (
                <Stack gap="xs">
                  <Group justify="space-between" align="center">
                    <div>
                      <Text size="xs" c="dimmed">
                        {revealed ? t('cccd.fullNumber') : t('cccd.stored')}
                      </Text>
                      <Text fw={600} ff="monospace">
                        {revealed ?? masked}
                      </Text>
                    </div>
                    <Group gap="xs">
                      {revealed ? (
                        <Button size="xs" variant="default" onClick={() => setRevealed(undefined)}>
                          {t('cccd.hide')}
                        </Button>
                      ) : (
                        !confirmingReveal && (
                          <Button size="xs" variant="light" onClick={() => setConfirmingReveal(true)}>
                            {t('cccd.reveal')}
                          </Button>
                        )
                      )}
                      {!editing && (
                        <Button
                          size="xs"
                          variant="subtle"
                          onClick={() => {
                            saveMut.reset();
                            setSubmitted(false);
                            setEditing(true);
                          }}
                        >
                          {t('cccd.update')}
                        </Button>
                      )}
                    </Group>
                  </Group>

                  {!revealed && confirmingReveal && (
                    <Alert color="orange" title={t('cccd.revealConfirmTitle')}>
                      <Text size="sm">{t('cccd.revealConfirmHint')}</Text>
                      <Group gap="xs" mt="xs">
                        <Button
                          size="xs"
                          variant="default"
                          onClick={() => {
                            revealGeneration.current++;
                            revealMut.reset();
                            setConfirmingReveal(false);
                          }}
                        >
                          {t('common.cancel')}
                        </Button>
                        <Button
                          size="xs"
                          color="orange"
                          loading={revealMut.isPending}
                          onClick={() => revealMut.mutate(++revealGeneration.current)}
                        >
                          {t('cccd.revealConfirm')}
                        </Button>
                      </Group>
                    </Alert>
                  )}

                  <ProblemAlert error={revealMut.error} />
                </Stack>
              ) : (
                <Text size="sm" c="dimmed">
                  {t('cccd.notRecorded')}
                </Text>
              )}

              {showForm && (
                <form onSubmit={handleSubmit} noValidate>
                  <Stack gap="sm">
                    <TextInput
                      label={t('cccd.number')}
                      placeholder={t('cccd.numberPlaceholder')}
                      maxLength={12}
                      inputMode="numeric"
                      value={number}
                      onChange={(e) => {
                        setNumber(e.currentTarget.value.replace(/\D/g, '').slice(0, 12));
                        saveMut.reset();
                      }}
                      error={submitted && !formatOk ? t('cccd.errFormat') : undefined}
                    />

                    {mismatch?.hasMismatch && (
                      <Alert color="orange" title={t('cccd.mismatchTitle')}>
                        <Text size="sm" mb="xs">
                          {t('cccd.mismatchDetail', {
                            cccdGender: t(`gender.${mismatch.decodedGender}`),
                            cccdYear: mismatch.decodedBirthYear,
                            recordGender: t(`gender.${mismatch.recordGender ?? 'unknown'}`, {
                              defaultValue: t('cccd.unknown'),
                            }),
                            recordYear: mismatch.recordBirthYear ?? t('cccd.unknown'),
                          })}
                        </Text>
                        <Textarea
                          label={t('cccd.mismatchReason')}
                          placeholder={t('cccd.mismatchReasonPlaceholder')}
                          maxLength={CCCD_REASON_MAX}
                          autosize
                          minRows={2}
                          value={reason}
                          onChange={(e) => {
                            setReason(e.currentTarget.value);
                            saveMut.reset();
                          }}
                          error={submitted && !reasonOk ? t('cccd.errReason') : undefined}
                        />
                      </Alert>
                    )}

                    <Checkbox
                      label={t('cccd.consent')}
                      checked={consent}
                      onChange={(e) => setConsent(e.currentTarget.checked)}
                      error={submitted && !consent ? t('cccd.errConsent') : undefined}
                    />

                    <ProblemAlert error={saveMut.error} />
                    {saveMut.error instanceof ApiError && saveMut.error.code === 'duplicate-patient-suspected' && (
                      <Alert color="orange">{t('cccd.duplicateHint')}</Alert>
                    )}

                    <Group justify="flex-end" mt="xs">
                      {editing ? (
                        <Button variant="default" onClick={() => setEditing(false)} disabled={saveMut.isPending}>
                          {t('common.cancel')}
                        </Button>
                      ) : (
                        <Button variant="default" onClick={onClose} disabled={saveMut.isPending}>
                          {dismissLabel}
                        </Button>
                      )}
                      <Button type="submit" loading={saveMut.isPending}>
                        {t('cccd.save')}
                      </Button>
                    </Group>
                  </Stack>
                </form>
              )}

              {!showForm && (
                <Group justify="flex-end" mt="xs">
                  <Button variant="default" onClick={onClose}>
                    {dismissLabel}
                  </Button>
                </Group>
              )}
            </>
          )
        )}
      </Stack>
    </Modal>
  );
}
