import {
  Alert,
  Button,
  Checkbox,
  Group,
  Modal,
  Radio,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import {
  confirmRelativeLink,
  createDependentProfile,
  requestRelativeLink,
  revokeProfileLink,
  type ManagedProfile,
} from '@/api/clinical';
import { vnToday } from '@/api/vnTime';
import { ProblemAlert } from '@/components/ui';
import { VN_MOBILE_PHONE_RE } from './registrationForm';

/** C23: add a dependent child (< 16 years old) with mandatory guardian declaration. */
export function AddChildModal(props: { readonly onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [family, setFamily] = useState('');
  const [given, setGiven] = useState('');
  const [birthDate, setBirthDate] = useState('');
  const [gender, setGender] = useState<string | null>('female');
  const [declaration, setDeclaration] = useState(false);
  const [submitted, setSubmitted] = useState(false);

  const mut = useMutation({
    mutationFn: () =>
      createDependentProfile({
        family,
        given,
        birthDate,
        gender: gender as 'male' | 'female' | 'other',
        declaration: true,
      }),
    onSuccess: (created) => {
      notifications.show({
        color: 'teal',
        message: t('relatives.childCreated', { name: created.displayName ?? created.patientId }),
      });
      void queryClient.invalidateQueries({ queryKey: ['my-profiles'] });
      void queryClient.invalidateQueries({ queryKey: ['me'] });
      props.onClose();
    },
  });

  const birth = dayjs(birthDate);
  const today = vnToday();
  const tooOld = !!birthDate && (!birth.isValid() || birth.isAfter(today) || today.diff(birth, 'year') >= 16);
  const valid = !!family.trim() && !!given.trim() && !!birthDate && !!gender && !tooOld && declaration;

  function submit(e: FormEvent): void {
    e.preventDefault();
    setSubmitted(true);
    if (!valid || mut.isPending) return;
    mut.mutate();
  }

  return (
    <Modal opened onClose={props.onClose} title={t('relatives.childTitle')}>
      <form onSubmit={submit} noValidate>
        <Stack gap="sm">
          <Text size="sm" c="dimmed">
            {t('relatives.childHint')}
          </Text>
          <SimpleGrid cols={{ base: 1, sm: 2 }}>
            <TextInput
              label={t('relatives.family')}
              value={family}
              onChange={(e) => setFamily(e.currentTarget.value)}
              error={submitted && !family.trim() ? t('relatives.errRequired') : undefined}
            />
            <TextInput
              label={t('relatives.given')}
              value={given}
              onChange={(e) => setGiven(e.currentTarget.value)}
              error={submitted && !given.trim() ? t('relatives.errRequired') : undefined}
            />
          </SimpleGrid>
          <SimpleGrid cols={{ base: 1, sm: 2 }}>
            <TextInput
              type="date"
              label={t('relatives.birthDate')}
              value={birthDate}
              onChange={(e) => setBirthDate(e.currentTarget.value)}
              error={
                submitted && !birthDate
                  ? t('relatives.errRequired')
                  : submitted && tooOld
                    ? t('relatives.errUnder16')
                    : undefined
              }
            />
            <Select
              label={t('relatives.gender')}
              data={[
                { value: 'female', label: t('gender.female') },
                { value: 'male', label: t('gender.male') },
                { value: 'other', label: t('gender.other') },
              ]}
              value={gender}
              onChange={setGender}
            />
          </SimpleGrid>
          <Checkbox
            label={t('relatives.declaration')}
            checked={declaration}
            onChange={(e) => setDeclaration(e.currentTarget.checked)}
            error={submitted && !declaration ? t('relatives.errDeclaration') : undefined}
          />
          <ProblemAlert error={mut.error} />
          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={props.onClose} disabled={mut.isPending}>
              {t('common.cancel')}
            </Button>
            <Button type="submit" loading={mut.isPending}>
              {t('relatives.addChild')}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}

/** C24 -> C25: request an OTP to an adult relative's email or phone on file, then confirm with the 6-digit OTP. */
export function AddRelativeModal(props: { readonly onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [name, setName] = useState('');
  const [birthDate, setBirthDate] = useState('');
  const [email, setEmail] = useState('');
  const [phone, setPhone] = useState('');
  const [scope, setScope] = useState<'booking' | 'records'>('booking');
  const [requestId, setRequestId] = useState<string | undefined>();
  const [otp, setOtp] = useState('');
  const [submittedStep1, setSubmittedStep1] = useState(false);
  const [submittedStep2, setSubmittedStep2] = useState(false);

  const reqMut = useMutation({
    mutationFn: () =>
      requestRelativeLink({
        name,
        birthDate,
        phone: phone.trim() || undefined,
        email: email.trim() || undefined,
        scope,
      }),
    onSuccess: (res) => {
      setRequestId(res.requestId);
    },
  });

  const confirmMut = useMutation({
    mutationFn: () => confirmRelativeLink(requestId!, otp),
    onSuccess: (created) => {
      notifications.show({
        color: 'teal',
        message: t('relatives.relativeLinked', { name: created.displayName ?? created.patientId }),
      });
      void queryClient.invalidateQueries({ queryKey: ['my-profiles'] });
      void queryClient.invalidateQueries({ queryKey: ['me'] });
      props.onClose();
    },
  });

  const nameParts = name.trim().split(/\s+/).filter(Boolean);
  const nameValid = nameParts.length >= 2;
  const trimmedEmail = email.trim();
  const trimmedPhone = phone.trim();
  const emailInvalid = Boolean(trimmedEmail) && !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(trimmedEmail);
  const phoneInvalid = Boolean(trimmedPhone) && !VN_MOBILE_PHONE_RE.test(trimmedPhone);
  const hasContact = Boolean(trimmedEmail) || Boolean(trimmedPhone);
  const step1Valid = nameValid && !!birthDate && hasContact && !emailInvalid && !phoneInvalid;
  const otpValid = /^\d{6}$/.test(otp.trim());

  function submitRequest(e: FormEvent): void {
    e.preventDefault();
    setSubmittedStep1(true);
    if (!step1Valid || reqMut.isPending) return;
    reqMut.mutate();
  }

  function submitConfirm(e: FormEvent): void {
    e.preventDefault();
    setSubmittedStep2(true);
    if (!otpValid || confirmMut.isPending) return;
    confirmMut.mutate();
  }

  return (
    <Modal opened onClose={props.onClose} title={t('relatives.relativeTitle')} size="lg">
      {!requestId ? (
        <form onSubmit={submitRequest} noValidate>
          <Stack gap="sm">
            <Text size="sm" c="dimmed">
              Nhập họ tên, ngày sinh và <strong>Email</strong> (để nhận mã OTP 6 số gửi trực tiếp về hộp thư) hoặc{' '}
              <strong>Số điện thoại</strong> đã lưu trong hồ sơ bệnh viện của người thân.
            </Text>
            <SimpleGrid cols={{ base: 1, sm: 2 }}>
              <TextInput
                label={t('relatives.fullName')}
                placeholder="Ví dụ: Trần Thị Bình"
                value={name}
                onChange={(e) => setName(e.currentTarget.value)}
                error={
                  submittedStep1 && !name.trim()
                    ? t('relatives.errRequired')
                    : submittedStep1 && !nameValid
                      ? 'Vui lòng nhập đầy đủ họ và tên (ít nhất 2 từ).'
                      : undefined
                }
              />
              <TextInput
                type="date"
                label={t('relatives.birthDate')}
                value={birthDate}
                onChange={(e) => setBirthDate(e.currentTarget.value)}
                error={submittedStep1 && !birthDate ? t('relatives.errRequired') : undefined}
              />
            </SimpleGrid>
            <SimpleGrid cols={{ base: 1, sm: 2 }}>
              <TextInput
                type="email"
                label="Email nhận mã OTP"
                placeholder="nguoi-than@gmail.com"
                value={email}
                onChange={(e) => setEmail(e.currentTarget.value)}
                error={
                  submittedStep1 && emailInvalid
                    ? 'Địa chỉ email không hợp lệ.'
                    : submittedStep1 && !hasContact
                      ? 'Vui lòng nhập Email hoặc Số điện thoại.'
                      : undefined
                }
              />
              <TextInput
                label={t('relatives.phone')}
                placeholder="0901234567 (tùy chọn nếu đã nhập Email)"
                value={phone}
                onChange={(e) => setPhone(e.currentTarget.value)}
                error={
                  submittedStep1 && phoneInvalid
                    ? t('profile.errPhone')
                    : submittedStep1 && !hasContact
                      ? t('relatives.errRequired')
                      : undefined
                }
              />
            </SimpleGrid>
            <Radio.Group
              label={t('relatives.scopeLabel')}
              value={scope}
              onChange={(v) => setScope(v === 'records' ? 'records' : 'booking')}
            >
              <Stack gap="xs" mt={4}>
                <Radio
                  value="booking"
                  label={t('relatives.scope.booking')}
                  description={t('relatives.scopeBookingDesc')}
                />
                <Radio
                  value="records"
                  label={t('relatives.scope.records')}
                  description={t('relatives.scopeRecordsDesc')}
                />
              </Stack>
            </Radio.Group>
            <ProblemAlert error={reqMut.error} />
            <Group justify="flex-end" mt="xs">
              <Button variant="default" onClick={props.onClose} disabled={reqMut.isPending}>
                {t('common.cancel')}
              </Button>
              <Button type="submit" loading={reqMut.isPending}>
                {t('relatives.sendOtp')}
              </Button>
            </Group>
          </Stack>
        </form>
      ) : (
        <form onSubmit={submitConfirm} noValidate>
          <Stack gap="sm">
            <Alert color="blue" variant="light">
              {trimmedEmail
                ? `Nếu thông tin trùng khớp với hồ sơ tại viện, mã OTP gồm 6 chữ số đã được gửi tới email ${trimmedEmail}.`
                : t('relatives.otpSent')}
            </Alert>
            <TextInput
              label={t('relatives.otpLabel')}
              maxLength={6}
              inputMode="numeric"
              value={otp}
              onChange={(e) => setOtp(e.currentTarget.value.replace(/\D/g, '').slice(0, 6))}
              error={submittedStep2 && !otpValid ? t('relatives.errOtp') : undefined}
            />
            <ProblemAlert error={confirmMut.error} />
            <Group justify="flex-end" mt="xs">
              <Button variant="default" onClick={props.onClose} disabled={confirmMut.isPending}>
                {t('common.cancel')}
              </Button>
              <Button type="submit" loading={confirmMut.isPending}>
                {t('relatives.confirmOtp')}
              </Button>
            </Group>
          </Stack>
        </form>
      )}
    </Modal>
  );
}

/** C26: confirm revoking a child or adult relative link. */
export function RevokeLinkModal(props: { readonly profile: ManagedProfile; readonly onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const displayName = props.profile.displayName ?? props.profile.patientId;

  const mut = useMutation({
    mutationFn: () => revokeProfileLink(props.profile.profileId),
    onSuccess: () => {
      notifications.show({ color: 'teal', message: t('relatives.revoked', { name: displayName }) });
      void queryClient.invalidateQueries({ queryKey: ['my-profiles'] });
      void queryClient.invalidateQueries({ queryKey: ['me'] });
      props.onClose();
    },
  });

  return (
    <Modal opened onClose={props.onClose} title={t('relatives.revokeTitle')}>
      <Stack gap="sm">
        <Text size="sm">{t('relatives.revokeConfirm', { name: displayName })}</Text>
        <ProblemAlert error={mut.error} />
        <Group justify="flex-end" mt="xs">
          <Button variant="default" onClick={props.onClose} disabled={mut.isPending}>
            {t('common.cancel')}
          </Button>
          <Button color="red.9" loading={mut.isPending} onClick={() => mut.mutate()}>
            {t('relatives.revoke')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
