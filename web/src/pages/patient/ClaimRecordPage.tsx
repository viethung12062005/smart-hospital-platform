import { Alert, Button, Group, SimpleGrid, Stack, Text, TextInput } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { IconCircleCheck, IconInfoCircle } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useEffect, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { claimRecord, getMe, verifyClaimRecord } from '@/api/clinical';
import { ApiError } from '@/api/client';
import { vnToday } from '@/api/vnTime';
import { BackBar, Card, Loading, PageHeader, ProblemAlert } from '@/components/ui';
import { VN_MOBILE_PHONE_RE } from './registrationForm';

const PHONE = VN_MOBILE_PHONE_RE;
const EMAIL_RE = /^[^@\s]+@[^@\s]+\.[^@\s]+$/;
const RESEND_SECONDS = 30;

/**
 * WEB-36 (US-078 / SCR:claim-record): link an existing hospital record via C27 -> C28.
 * Verification codes are delivered by email only; phone-only requests are refused with a clear
 * message and never display "code sent". Neutrality (AC-CL.2) is preserved for valid email requests.
 */
export function ClaimRecordPage() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const me = useQuery({ queryKey: ['me'], queryFn: getMe });

  const [family, setFamily] = useState('');
  const [given, setGiven] = useState('');
  const [birthDate, setBirthDate] = useState('');
  const [email, setEmail] = useState('');
  const [phone, setPhone] = useState('');
  const [otp, setOtp] = useState('');
  const [sent, setSent] = useState(false);
  const [resendIn, setResendIn] = useState(0);
  const [submittedForm, setSubmittedForm] = useState(false);
  const [submittedOtp, setSubmittedOtp] = useState(false);
  const [claimedPatientId, setClaimedPatientId] = useState<string | undefined>();

  const counting = resendIn > 0;
  useEffect(() => {
    if (!counting) return;
    const id = window.setInterval(() => {
      setResendIn((prev) => (prev <= 1 ? 0 : prev - 1));
    }, 1000);
    return () => window.clearInterval(id);
  }, [counting]);

  const claimMut = useMutation({
    mutationFn: () =>
      claimRecord({
        family,
        given,
        birthDate,
        email,
        phone: phone.trim() || undefined,
      }),
    onSuccess: () => {
      setSent(true);
      setResendIn(RESEND_SECONDS);
      verifyMut.reset();
    },
  });

  const verifyMut = useMutation({
    mutationFn: () => verifyClaimRecord(otp),
    onSuccess: (res) => {
      setClaimedPatientId(res.patientId);
      notifications.show({ color: 'teal', message: t('claim.successTitle') });
      void queryClient.invalidateQueries({ queryKey: ['me'] });
      void queryClient.invalidateQueries({ queryKey: ['my-profiles'] });
      void queryClient.invalidateQueries({ queryKey: ['patient', res.patientId] });
      void queryClient.invalidateQueries({ queryKey: ['patient-versioned', res.patientId] });
    },
  });

  const today = vnToday();
  const birth = dayjs(birthDate);
  const birthInvalid =
    !!birthDate && (!birth.isValid() || birth.isAfter(today) || birth.isBefore(today.subtract(120, 'year')));
  const trimmedEmail = email.trim();
  const trimmedPhone = phone.trim();
  const emailInvalid = !!trimmedEmail && !EMAIL_RE.test(trimmedEmail);
  const phoneInvalid = !!trimmedPhone && !PHONE.test(trimmedPhone);
  const phoneOnlyError = submittedForm && !trimmedEmail && !!trimmedPhone;
  const formValid =
    !!family.trim() &&
    !!given.trim() &&
    !!birthDate &&
    !birthInvalid &&
    !!trimmedEmail &&
    !emailInvalid &&
    !phoneInvalid;
  const otpValid = /^\d{6}$/.test(otp.trim());

  function editField(apply: () => void): void {
    // The form stays locked while C27 is in flight, so a late response can never open the OTP step for edited details.
    if (claimMut.isPending) return;
    apply();
    if (sent) {
      setSent(false);
      setOtp('');
      setResendIn(0);
      setSubmittedOtp(false);
    }
    claimMut.reset();
    verifyMut.reset();
  }

  function submitClaim(e: FormEvent): void {
    e.preventDefault();
    setSubmittedForm(true);
    if (!formValid || claimMut.isPending) return;
    claimMut.mutate();
  }

  function resendCode(): void {
    if (resendIn > 0 || !formValid || claimMut.isPending) return;
    claimMut.mutate();
  }

  function submitVerify(e: FormEvent): void {
    e.preventDefault();
    setSubmittedOtp(true);
    if (!otpValid || verifyMut.isPending) return;
    verifyMut.mutate();
  }

  // The clinical API sends English `detail`; show localized copy for the claim error codes.
  const errorCopy = {
    'otp-invalid': t('claim.err.otp-invalid'),
    'otp-locked': t('claim.err.otp-locked'),
    'otp-rate-limited': t('claim.err.otp-rate-limited'),
    'record-already-linked': t('claim.err.record-already-linked'),
    'validation-failed': t('claim.err.email-required'),
  };

  const alreadyLinkedErr = verifyMut.error instanceof ApiError && verifyMut.error.code === 'record-already-linked';

  return (
    <div className="shp-page">
      <BackBar to="/profile" label={t('nav.profile')} />
      <PageHeader title={t('claim.title')} sub={t('claim.sub')} />
      <ProblemAlert error={me.error} />

      {me.isLoading ? (
        <Loading />
      ) : claimedPatientId ? (
        <Alert color="teal" icon={<IconCircleCheck size={18} />} title={t('claim.successTitle')}>
          <Text size="sm">{t('claim.successBody')}</Text>
          <Group mt="md">
            <Button component={Link} to="/profile">
              {t('claim.toProfile')}
            </Button>
            <Button component={Link} to="/book" variant="default">
              {t('claim.toBook')}
            </Button>
          </Group>
        </Alert>
      ) : me.data?.fhirUser ? (
        <Alert color="blue" icon={<IconInfoCircle size={18} />} title={t('claim.alreadyLinkedTitle')}>
          <Text size="sm">{t('claim.alreadyLinkedBody')}</Text>
          <Button component={Link} to="/profile" size="xs" variant="light" mt="xs">
            {t('claim.toProfile')}
          </Button>
        </Alert>
      ) : (
        <Card title={t('claim.cardTitle')}>
          <Stack gap="md" maw={640}>
            <form onSubmit={submitClaim} noValidate>
              <Stack gap="sm">
                <SimpleGrid cols={{ base: 1, sm: 2 }}>
                  <TextInput
                    required
                    disabled={claimMut.isPending}
                    label={t('profile.family')}
                    value={family}
                    onChange={(e) => {
                      const v = e.currentTarget.value;
                      editField(() => setFamily(v));
                    }}
                    error={submittedForm && !family.trim() ? t('profile.errRequired') : undefined}
                  />
                  <TextInput
                    required
                    disabled={claimMut.isPending}
                    label={t('profile.given')}
                    value={given}
                    onChange={(e) => {
                      const v = e.currentTarget.value;
                      editField(() => setGiven(v));
                    }}
                    error={submittedForm && !given.trim() ? t('profile.errRequired') : undefined}
                  />
                  <TextInput
                    required
                    disabled={claimMut.isPending}
                    type="date"
                    label={t('patient.birthDate')}
                    value={birthDate}
                    onChange={(e) => {
                      const v = e.currentTarget.value;
                      editField(() => setBirthDate(v));
                    }}
                    error={
                      submittedForm && !birthDate
                        ? t('profile.errRequired')
                        : submittedForm && birthInvalid
                          ? t('profile.errBirthDate')
                          : undefined
                    }
                  />
                  <TextInput
                    required
                    disabled={claimMut.isPending}
                    type="email"
                    label={t('claim.emailLabel')}
                    placeholder="email@example.com"
                    value={email}
                    onChange={(e) => {
                      const v = e.currentTarget.value;
                      editField(() => setEmail(v));
                    }}
                    error={
                      phoneOnlyError
                        ? t('claim.err.email-required')
                        : submittedForm && !trimmedEmail
                          ? t('profile.errRequired')
                          : submittedForm && emailInvalid
                            ? t('profile.errEmail')
                            : undefined
                    }
                  />
                  <TextInput
                    disabled={claimMut.isPending}
                    type="tel"
                    label={t('claim.phoneOptionalLabel')}
                    placeholder="0901234567"
                    value={phone}
                    onChange={(e) => {
                      const v = e.currentTarget.value;
                      editField(() => setPhone(v));
                    }}
                    error={submittedForm && phoneInvalid ? t('profile.errPhone') : undefined}
                  />
                </SimpleGrid>

                <ProblemAlert error={claimMut.error} messages={errorCopy} />

                <Group>
                  {!sent && (
                    <Button type="submit" loading={claimMut.isPending}>
                      {t('claim.submit')}
                    </Button>
                  )}
                  <Button component={Link} to="/profile" variant="subtle" disabled={claimMut.isPending}>
                    {t('claim.backToRegister')}
                  </Button>
                </Group>
              </Stack>
            </form>

            {sent && (
              <Stack gap="sm">
                <Alert color="blue" variant="light" icon={<IconInfoCircle size={18} />}>
                  {t('claim.sentBanner')}
                </Alert>

                <form onSubmit={submitVerify} noValidate>
                  <Stack gap="sm">
                    <TextInput
                      required
                      label={t('claim.otpLabel')}
                      description={t('claim.otpHint')}
                      maxLength={6}
                      inputMode="numeric"
                      value={otp}
                      onChange={(e) => setOtp(e.currentTarget.value.replace(/\D/g, '').slice(0, 6))}
                      error={submittedOtp && !otpValid ? t('claim.errOtp') : undefined}
                      maw={280}
                    />
                    <ProblemAlert error={verifyMut.error} messages={errorCopy} />
                    {alreadyLinkedErr && (
                      <Alert color="orange" icon={<IconInfoCircle size={18} />} title={t('claim.counterTitle')}>
                        {t('claim.counterBody')}
                      </Alert>
                    )}
                    <Group>
                      <Button type="submit" loading={verifyMut.isPending}>
                        {t('claim.confirm')}
                      </Button>
                      <Button
                        type="button"
                        variant="default"
                        disabled={resendIn > 0 || claimMut.isPending}
                        loading={claimMut.isPending}
                        onClick={resendCode}
                      >
                        {resendIn > 0 ? t('claim.resendWait', { seconds: resendIn }) : t('claim.resend')}
                      </Button>
                    </Group>
                  </Stack>
                </form>
              </Stack>
            )}
          </Stack>
        </Card>
      )}
    </div>
  );
}
