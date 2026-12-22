import {
  Alert,
  Box,
  Button,
  Checkbox,
  CopyButton,
  Divider,
  Group,
  Modal,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import type { Practitioner, PractitionerRole } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import {
  IconCheck,
  IconCircleCheck,
  IconCopy,
  IconKey,
  IconLock,
  IconLockOpen,
  IconQrcode,
  IconRefresh,
  IconSearch,
  IconShieldLock,
  IconSparkles,
  IconUserPlus,
} from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { etagOf } from '@/api/client';
import {
  createPractitioner,
  createPractitionerRole,
  listAdminUsers,
  provisionStaffAccount,
  searchPractitionerRoles,
  searchPractitioners,
  updateAdminUser,
  type AdminUserAccount,
} from '@/api/clinical';
import { formatName } from '@/api/fhir';
import {
  createSchedule,
  generateSlots,
  getScheduleTemplates,
  replaceScheduleTemplates,
  type ScheduleTemplateInput,
} from '@/api/scheduling';
import { SPECIALTIES, specialtyName, systemUrl } from '@/api/terminology';
import { vnDateTime, vnToday } from '@/api/vnTime';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, KpiTile, Loading, PageHeader, ProblemAlert } from '@/components/ui';

type StaffRole = 'doctor' | 'nurse';
type RoleFilter = 'staff' | 'doctor' | 'nurse' | 'all';

const DOCTOR_PREFIXES = ['BS.', 'ThS.BS.', 'TS.BS.', 'BS.CKI', 'BS.CKII'] as const;
const NURSE_PREFIXES = ['ĐD.', 'CN.ĐD.'] as const;

/** `tone` picks an `shp-chip` variant: its token pairs keep WCAG AA contrast, unlike Mantine's light badges. */
const ROLE_LABELS: Readonly<Record<string, { label: string; tone: string }>> = {
  doctor: { label: 'Bác sĩ', tone: 'teal' },
  nurse: { label: 'Điều dưỡng', tone: 'info' },
  admin: { label: 'Quản trị', tone: 'violet' },
  dpo: { label: 'DPO', tone: 'violet' },
  patient: { label: 'Bệnh nhân', tone: 'muted' },
};

const STAFF_CODE_RE = /^NV-\d{4}$/;
const USERNAME_RE = /^[a-zA-Z0-9._-]{3,64}$/;
const EMAIL_RE = /^[^@\s]+@[^@\s]+\.[^@\s]+$/;

interface CreatedStaffSummary {
  readonly fullName: string;
  readonly staffCode: string;
  readonly practitionerId: string;
  readonly role: StaffRole;
  readonly specialty?: string;
  readonly username: string;
  readonly email: string;
  readonly password: string;
  readonly requireTotp: boolean;
  readonly scheduleSummary?: string;
  readonly scheduleSkippedNotice?: string;
}

function nextAvailableStaffCode(practitioners: readonly Practitioner[]): string {
  const used = new Set<number>();
  let maxNum = 200;
  for (const p of practitioners) {
    const code = p.identifier?.find((i) => i.system === 'urn:shp:practitioner')?.value ?? '';
    const match = /^NV-(\d{4})$/.exec(code);
    if (match) {
      const n = Number(match[1]);
      used.add(n);
      if (n > maxNum && n < 9900) maxNum = n;
    }
  }
  let candidate = maxNum + 1;
  while (used.has(candidate) && candidate <= 9999) candidate += 1;
  return `NV-${String(Math.min(candidate, 9999)).padStart(4, '0')}`;
}

function slugifyUsername(role: StaffRole, given: string, family: string): string {
  const fold = (s: string) =>
    s
      .normalize('NFD')
      .replace(/[\u0300-\u036f]/g, '')
      .replace(/[đĐ]/g, 'd')
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, '');
  const givenParts = given.trim().split(/\s+/).filter(Boolean);
  const firstName = fold(givenParts.at(-1) ?? '');
  const middleInitials = givenParts
    .slice(0, -1)
    .map((w) => fold(w)[0] ?? '')
    .join('');
  const famInitial = fold(family)[0] ?? '';
  const core = `${firstName}${famInitial}${middleInitials}`.slice(0, 24);
  if (!core) return '';
  return `${role === 'doctor' ? 'bs' : 'dd'}.${core}`;
}

function generateSamplePassword(): string {
  const alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789';
  const bytes = new Uint8Array(10);
  crypto.getRandomValues(bytes);
  let token = '';
  for (const b of bytes) {
    token += alphabet[b % alphabet.length];
  }
  return `Shp@${token}!9`;
}

function buildSampleDoctorTemplates(validFrom: string): ScheduleTemplateInput[] {
  const rows: ScheduleTemplateInput[] = [];
  for (let weekday = 1; weekday <= 6; weekday++) {
    rows.push({
      weekday,
      startTime: '08:00',
      endTime: '11:30',
      slotMinutes: 30,
      validFrom,
      validTo: null,
    });
    rows.push({
      weekday,
      startTime: '13:30',
      endTime: '17:00',
      slotMinutes: 30,
      validFrom,
      validTo: null,
    });
    if (weekday <= 5) {
      rows.push({
        weekday,
        startTime: '17:30',
        endTime: '20:00',
        slotMinutes: 30,
        validFrom,
        validTo: null,
      });
    }
  }
  return rows;
}

async function fetchAllAdminUsers(): Promise<AdminUserAccount[]> {
  const out: AdminUserAccount[] = [];
  let token: string | undefined;
  for (let page = 0; page < 5; page++) {
    const res = await listAdminUsers(100, token);
    out.push(...(res.items ?? []));
    token = res.nextPageToken ?? undefined;
    if (!token) break;
  }
  return out;
}

/**
 * Admin Staff Provisioning & MFA Management (/staff-accounts):
 * Creates FHIR Practitioner + PractitionerRole + Keycloak user account with required TOTP MFA setup,
 * lists linked accounts, locks/unlocks accounts, and resets TOTP QR setup on demand.
 */
export function StaffAccountsPage() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const queryClient = useQueryClient();
  const [roleFilter, setRoleFilter] = useState<RoleFilter>('staff');
  const [keyword, setKeyword] = useState('');
  const [createOpen, setCreateOpen] = useState(false);
  const [createdSummary, setCreatedSummary] = useState<CreatedStaffSummary | null>(null);

  const accountsQuery = useQuery({
    queryKey: ['admin-users'],
    queryFn: fetchAllAdminUsers,
  });
  const practitionersQuery = useQuery({
    queryKey: ['practitioners'],
    queryFn: searchPractitioners,
  });
  const rolesQuery = useQuery({
    queryKey: ['practitioner-roles'],
    queryFn: searchPractitionerRoles,
  });

  const practitionerById = useMemo(() => {
    const map = new Map<string, { readonly name: string; readonly staffCode?: string }>();
    for (const p of practitionersQuery.data ?? []) {
      if (!p.id) continue;
      const staffCode = p.identifier?.find((i) => i.system === 'urn:shp:practitioner')?.value;
      map.set(`Practitioner/${p.id}`, {
        name: formatName(p.name),
        staffCode,
      });
    }
    return map;
  }, [practitionersQuery.data]);

  const specialtiesByPractitioner = useMemo(() => {
    const map = new Map<string, string[]>();
    for (const r of rolesQuery.data ?? []) {
      if (r.active === false) continue;
      const ref = r.practitioner?.reference;
      const code = r.specialty?.[0]?.coding?.[0]?.code;
      if (!ref || !code) continue;
      const existing = map.get(ref) ?? [];
      if (!existing.includes(code)) map.set(ref, [...existing, code]);
    }
    return map;
  }, [rolesQuery.data]);

  const accountToastLabel = (row: AdminUserAccount, updated: AdminUserAccount): string => {
    const candidates = [
      practitionerById.get(row.fhirUser)?.name,
      row.displayName,
      row.username,
      updated.username,
      row.subject,
    ];
    return candidates.find((v) => typeof v === 'string' && v.trim().length > 0)?.trim() ?? row.subject;
  };

  const toggleLockMut = useMutation({
    mutationFn: (row: AdminUserAccount) =>
      updateAdminUser(row.subject, { disabled: !row.disabled }, `W/"${row.version}"`),
    onSuccess: (updated, row) => {
      // GET/PUT /api/v1/admin/users return username=null on the real clinical service, so prefer the linked
      // Practitioner name before username/subject and skip blank strings.
      const name = accountToastLabel(row, updated);
      notifications.show({
        color: updated.disabled ? 'orange' : 'teal',
        message: updated.disabled ? `Đã khóa tài khoản ${name}.` : `Đã mở khóa tài khoản ${name}.`,
      });
      void queryClient.invalidateQueries({ queryKey: ['admin-users'] });
    },
  });

  const resetTotpMut = useMutation({
    mutationFn: (row: AdminUserAccount) => updateAdminUser(row.subject, { resetTotp: true }, `W/"${row.version}"`),
    onSuccess: (updated, row) => {
      const name = accountToastLabel(row, updated);
      notifications.show({
        color: 'teal',
        message: `Đã cấp lại yêu cầu quét QR TOTP cho ${name}. Lần đăng nhập tiếp theo sẽ hiển thị mã QR Google Authenticator.`,
      });
      void queryClient.invalidateQueries({ queryKey: ['admin-users'] });
    },
  });

  const allAccounts = useMemo(() => accountsQuery.data ?? [], [accountsQuery.data]);
  const doctorCount = allAccounts.filter((a) => a.roles.includes('doctor')).length;
  const nurseCount = allAccounts.filter((a) => a.roles.includes('nurse')).length;
  const activeCount = allAccounts.filter((a) => !a.disabled).length;
  const disabledCount = allAccounts.filter((a) => a.disabled).length;

  const filteredRows = useMemo(() => {
    const q = keyword.trim().toLowerCase();
    return allAccounts.filter((acc) => {
      if (roleFilter === 'staff' && !acc.roles.some((r) => r === 'doctor' || r === 'nurse')) return false;
      if (roleFilter === 'doctor' && !acc.roles.includes('doctor')) return false;
      if (roleFilter === 'nurse' && !acc.roles.includes('nurse')) return false;
      if (!q) return true;
      const prac = practitionerById.get(acc.fhirUser);
      const specs = (specialtiesByPractitioner.get(acc.fhirUser) ?? []).map((s) => specialtyName(s)).join(' ');
      const haystack = [
        acc.displayName ?? '',
        prac?.name ?? '',
        prac?.staffCode ?? '',
        acc.username ?? '',
        acc.email ?? '',
        acc.subject,
        acc.fhirUser,
        specs,
      ]
        .join(' ')
        .toLowerCase();
      return haystack.includes(q);
    });
  }, [allAccounts, roleFilter, keyword, practitionerById, specialtiesByPractitioner]);

  const suggestedStaffCode = useMemo(
    () => nextAvailableStaffCode(practitionersQuery.data ?? []),
    [practitionersQuery.data],
  );

  return (
    <div className="shp-page">
      <PageHeader
        title="Quản lý nhân sự"
        sub="Khởi tạo hồ sơ nhân sự y tế (Bác sĩ, Điều dưỡng), cấp tài khoản công vụ Keycloak và quản lý xác thực 2 lớp Google Authenticator (TOTP MFA)."
        actions={
          <Group gap="xs">
            <Button
              variant="default"
              leftSection={<IconRefresh size={16} />}
              loading={accountsQuery.isFetching}
              onClick={() => {
                void accountsQuery.refetch();
                void practitionersQuery.refetch();
                void rolesQuery.refetch();
              }}
            >
              Làm mới
            </Button>
            <Button leftSection={<IconUserPlus size={16} />} onClick={() => setCreateOpen(true)}>
              Thêm nhân viên mới
            </Button>
          </Group>
        }
      />

      <div className="shp-kpis">
        <KpiTile
          value={allAccounts.length}
          label="Tổng tài khoản liên kết"
          active={roleFilter === 'all'}
          onClick={() => setRoleFilter('all')}
        />
        <KpiTile
          value={doctorCount}
          label="Bác sĩ"
          active={roleFilter === 'doctor'}
          onClick={() => setRoleFilter(roleFilter === 'doctor' ? 'staff' : 'doctor')}
        />
        <KpiTile
          value={nurseCount}
          label="Điều dưỡng"
          active={roleFilter === 'nurse'}
          onClick={() => setRoleFilter(roleFilter === 'nurse' ? 'staff' : 'nurse')}
        />
        <KpiTile value={`${activeCount} / ${disabledCount}`} label="Đang hoạt động / Đã khóa" />
      </div>

      <ProblemAlert error={accountsQuery.error ?? toggleLockMut.error ?? resetTotpMut.error} />

      <Card
        title="Danh sách tài khoản nhân sự & liên kết định danh"
        count={filteredRows.length}
        flush
        actions={
          <Group gap="xs" wrap="wrap">
            <SegmentedControl
              size="xs"
              value={roleFilter}
              onChange={(v) => setRoleFilter(v as RoleFilter)}
              data={[
                { value: 'staff', label: 'Nhân sự y tế (BS/ĐD)' },
                { value: 'doctor', label: 'Bác sĩ' },
                { value: 'nurse', label: 'Điều dưỡng' },
                { value: 'all', label: 'Tất cả' },
              ]}
            />
            <TextInput
              size="xs"
              w={270}
              aria-label={t('staffAccounts.searchLabel')}
              leftSection={<IconSearch size={14} />}
              placeholder={t('staffAccounts.searchPlaceholder')}
              value={keyword}
              onChange={(e) => setKeyword(e.currentTarget.value)}
            />
          </Group>
        }
      >
        {accountsQuery.isLoading ? (
          <Loading />
        ) : filteredRows.length === 0 ? (
          <EmptyState title="Chưa có tài khoản nhân sự nào khớp bộ lọc">
            <Button size="xs" mt="xs" leftSection={<IconUserPlus size={14} />} onClick={() => setCreateOpen(true)}>
              Thêm nhân viên mới
            </Button>
          </EmptyState>
        ) : (
          <div style={{ overflowX: 'auto' }}>
            <table className="shp-tbl">
              <thead>
                <tr>
                  <th>Họ tên & Mã nhân sự</th>
                  <th>Vai trò & Chuyên khoa</th>
                  <th>Định danh</th>
                  <th>Trạng thái</th>
                  <th>Bảo mật MFA</th>
                  <th style={{ textAlign: 'right' }}>Thao tác</th>
                </tr>
              </thead>
              <tbody>
                {filteredRows.map((row) => {
                  const prac = practitionerById.get(row.fhirUser);
                  const displayName =
                    prac?.name ||
                    row.displayName ||
                    row.username ||
                    (row.fhirUser ? ` Hồ sơ ${row.fhirUser}` : 'Tài khoản hệ thống');
                  const specs = specialtiesByPractitioner.get(row.fhirUser) ?? [];
                  const isStaffAccount = row.roles.some((r) => r !== 'patient');
                  const isSelf = user?.sub === row.subject;

                  return (
                    <tr key={row.subject}>
                      <td>
                        <div className="strong">{displayName}</div>
                        <Text size="xs" c="dimmed">
                          {[prac?.staffCode ? `Mã NS: ${prac.staffCode}` : undefined, row.fhirUser]
                            .filter(Boolean)
                            .join(' · ')}
                        </Text>
                      </td>
                      <td>
                        <Group gap={4} wrap="wrap">
                          {row.roles.map((r) => {
                            const meta = ROLE_LABELS[r] ?? { label: r, tone: 'muted' };
                            return (
                              <span key={r} className={`shp-chip shp-chip--${meta.tone}`}>
                                {meta.label}
                              </span>
                            );
                          })}
                        </Group>
                        {specs.length > 0 && (
                          <Text size="xs" c="dimmed" mt={3}>
                            {specs.map((s) => specialtyName(s)).join(', ')}
                          </Text>
                        )}
                      </td>
                      <td>
                        {row.username && <div className="strong">{row.username}</div>}
                        {row.email && (
                          <Text size="xs" c="dimmed">
                            {row.email}
                          </Text>
                        )}
                        <Text size="xs" c="dimmed" ff="monospace">
                          {row.subject}
                        </Text>
                        {row.updatedAt && (
                          <Text size="10px" c="dimmed">
                            v{row.version} · {vnDateTime(row.updatedAt)}
                          </Text>
                        )}
                      </td>
                      <td>
                        <span className={`shp-chip ${row.disabled ? 'shp-chip--danger' : 'shp-chip--ok'}`}>
                          <span className="dot" />
                          {row.disabled ? 'Đã khóa' : 'Đang hoạt động'}
                        </span>
                      </td>
                      <td>
                        {isStaffAccount ? (
                          <Group gap={4} wrap="nowrap">
                            <span className="shp-chip shp-chip--teal">
                              <IconShieldLock size={12} style={{ marginRight: 4 }} />
                              Bắt buộc TOTP 2FA
                            </span>
                          </Group>
                        ) : (
                          <span className="shp-chip shp-chip--muted"> Chuẩn bệnh nhân</span>
                        )}
                      </td>
                      <td className="tight" style={{ textAlign: 'right' }}>
                        <Group gap={6} justify="flex-end" wrap="nowrap">
                          {isStaffAccount && (
                            <Button
                              size="xs"
                              variant="light"
                              leftSection={<IconQrcode size={14} />}
                              loading={resetTotpMut.isPending && resetTotpMut.variables?.subject === row.subject}
                              onClick={() => resetTotpMut.mutate(row)}
                            >
                              Cấp lại QR TOTP
                            </Button>
                          )}
                          <Tooltip label="Không thể tự khóa tài khoản quản trị đang đăng nhập" disabled={!isSelf}>
                            <span>
                              <Button
                                size="xs"
                                variant={row.disabled ? 'filled' : 'default'}
                                color={row.disabled ? 'teal' : 'red'}
                                leftSection={row.disabled ? <IconLockOpen size={14} /> : <IconLock size={14} />}
                                disabled={isSelf}
                                loading={toggleLockMut.isPending && toggleLockMut.variables?.subject === row.subject}
                                onClick={() => toggleLockMut.mutate(row)}
                              >
                                {row.disabled ? 'Mở khóa' : 'Khóa'}
                              </Button>
                            </span>
                          </Tooltip>
                        </Group>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      {createOpen && (
        <CreateStaffModal
          initialStaffCode={suggestedStaffCode}
          onClose={() => setCreateOpen(false)}
          onCreated={(summary) => {
            setCreateOpen(false);
            setCreatedSummary(summary);
          }}
        />
      )}

      {createdSummary && <CreatedStaffQrGuideModal summary={createdSummary} onClose={() => setCreatedSummary(null)} />}
    </div>
  );
}

function CreateStaffModal(props: {
  readonly initialStaffCode: string;
  readonly onClose: () => void;
  readonly onCreated: (summary: CreatedStaffSummary) => void;
}) {
  const queryClient = useQueryClient();
  const [role, setRole] = useState<StaffRole>('doctor');
  const [prefix, setPrefix] = useState<string>('BS.');
  const [staffCode, setStaffCode] = useState(props.initialStaffCode);
  const [family, setFamily] = useState('');
  const [given, setGiven] = useState('');
  const [specialty, setSpecialty] = useState<string>('cardiology');
  const [autoSchedule, setAutoSchedule] = useState(true);
  const [username, setUsername] = useState('');
  const [usernameTouched, setUsernameTouched] = useState(false);
  const [email, setEmail] = useState('');
  const [emailTouched, setEmailTouched] = useState(false);
  const [password, setPassword] = useState(() => generateSamplePassword());
  const [requireTotp, setRequireTotp] = useState(true);
  const [submitted, setSubmitted] = useState(false);

  const prefixOptions = (role === 'doctor' ? DOCTOR_PREFIXES : NURSE_PREFIXES).map((p) => ({ value: p, label: p }));

  const syncSuggestions = (nextRole: StaffRole, nextFamily: string, nextGiven: string) => {
    const suggestedUser = slugifyUsername(nextRole, nextGiven, nextFamily);
    if (!usernameTouched) setUsername(suggestedUser);
    if (!emailTouched) setEmail(suggestedUser ? `${suggestedUser}@shp.local` : '');
  };

  const handleRoleChange = (next: StaffRole) => {
    setRole(next);
    const defaultPrefix = next === 'doctor' ? 'BS.' : 'ĐD.';
    setPrefix(defaultPrefix);
    if (next === 'nurse' && specialty === 'cardiology') {
      setSpecialty('internal-medicine');
    }
    syncSuggestions(next, family, given);
  };

  const cleanStaffCode = staffCode.trim().toUpperCase();
  const cleanFamily = family.trim();
  const cleanGiven = given.trim().replace(/\s+/g, ' ');
  const cleanUsername = username.trim();
  const cleanEmail = email.trim().toLowerCase();

  const staffCodeInvalid = !STAFF_CODE_RE.test(cleanStaffCode);
  const familyInvalid = cleanFamily.length === 0;
  const givenInvalid = cleanGiven.length === 0;
  const usernameInvalid = !USERNAME_RE.test(cleanUsername);
  const emailInvalid = !EMAIL_RE.test(cleanEmail);
  const passwordInvalid = password.length < 8;
  const valid =
    !staffCodeInvalid && !familyInvalid && !givenInvalid && !usernameInvalid && !emailInvalid && !passwordInvalid;

  const createMut = useMutation({
    mutationFn: async (): Promise<CreatedStaffSummary> => {
      const fullText = `${prefix} ${cleanFamily} ${cleanGiven}`.trim();
      // 1) Create SHP-profile-compliant FHIR Practitioner (01 §4.2: identifier NV-NNNN, active, name.prefix + name.text, work email)
      const practitionerBody: Practitioner = {
        resourceType: 'Practitioner',
        identifier: [{ system: 'urn:shp:practitioner', value: cleanStaffCode }],
        active: true,
        name: [{ prefix: [prefix], text: fullText }],
        telecom: [{ system: 'email', value: cleanEmail, use: 'work' }],
      };
      const createdPrac = await createPractitioner(practitionerBody);
      const pracId = createdPrac.id!;

      // 2) Create FHIR PractitionerRole (01 §4.2 & 15 §8: IdentityAccountService requires active PractitionerRole matching role code)
      const roleBody: PractitionerRole = {
        resourceType: 'PractitionerRole',
        active: true,
        practitioner: { reference: `Practitioner/${pracId}` },
        specialty: [{ coding: [{ system: systemUrl('specialty'), code: specialty }] }],
        code: [{ coding: [{ system: 'https://shp.example.org/fhir/CodeSystem/practitioner-role', code: role }] }],
      };
      await createPractitionerRole(roleBody);

      // 3) Provision Keycloak account & identity link via POST /api/v1/admin/users
      await provisionStaffAccount({
        fhirUser: `Practitioner/${pracId}`,
        roles: [role],
        username: cleanUsername,
        email: cleanEmail,
        password,
        firstName: cleanGiven,
        lastName: cleanFamily,
        requireTotp,
      });

      // 4) Optional best-effort sample schedule + 14-day slot generation for new Doctor
      let scheduleSummary: string | undefined;
      let scheduleSkippedNotice: string | undefined;
      if (role === 'doctor' && autoSchedule) {
        try {
          const today = vnToday();
          const todayIso = today.format('YYYY-MM-DD');
          const toIso = today.add(14, 'day').format('YYYY-MM-DD');
          const sched = await createSchedule({
            practitionerId: pracId,
            practitionerDisplay: fullText,
            specialty,
            active: true,
            comment: 'Phòng khám tiêu chuẩn',
          });
          const tplInfo = await getScheduleTemplates(sched.id!);
          await replaceScheduleTemplates(
            sched.id!,
            buildSampleDoctorTemplates(todayIso),
            tplInfo.etag ?? etagOf(sched),
          );
          const generated = await generateSlots(sched.id!, todayIso, toIso);
          scheduleSummary = `Đã mở lịch làm việc mẫu (Ca sáng, Ca chiều, Ca tối) và sinh ${generated.created} slot khám trong 14 ngày tới.`;
        } catch {
          scheduleSkippedNotice =
            'Hồ sơ bác sĩ và tài khoản đã tạo thành công. Bạn có thể cấu hình thêm lịch tuần chi tiết tại mục Lịch bác sĩ.';
        }
      }

      return {
        fullName: fullText,
        staffCode: cleanStaffCode,
        practitionerId: pracId,
        role,
        specialty,
        username: cleanUsername,
        email: cleanEmail,
        password,
        requireTotp,
        scheduleSummary,
        scheduleSkippedNotice,
      };
    },
    onSuccess: (summary) => {
      notifications.show({
        color: 'teal',
        message: `Đã khởi tạo nhân sự ${summary.fullName} (${summary.username}).`,
      });
      void queryClient.invalidateQueries({ queryKey: ['admin-users'] });
      void queryClient.invalidateQueries({ queryKey: ['practitioners'] });
      void queryClient.invalidateQueries({ queryKey: ['practitioner-roles'] });
      void queryClient.invalidateQueries({ queryKey: ['doctors'] });
      void queryClient.invalidateQueries({ queryKey: ['schedules'] });
      props.onCreated(summary);
    },
  });

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault();
    setSubmitted(true);
    if (!valid || createMut.isPending) return;
    createMut.mutate();
  };

  return (
    <Modal
      opened
      onClose={() => !createMut.isPending && props.onClose()}
      title="Thêm nhân viên y tế & cấp tài khoản công vụ"
      size="lg"
    >
      <form onSubmit={handleSubmit} noValidate>
        <Stack gap="sm">
          <ProblemAlert error={createMut.error} />

          <div>
            <Text size="sm" fw={500} mb={4}>
              Vai trò nhân sự
            </Text>
            <SegmentedControl
              fullWidth
              value={role}
              onChange={(v) => handleRoleChange(v as StaffRole)}
              data={[
                { value: 'doctor', label: 'Bác sĩ (Doctor)' },
                { value: 'nurse', label: 'Điều dưỡng (Nurse)' },
              ]}
            />
          </div>

          <SimpleGrid cols={{ base: 1, sm: 2 }}>
            <Select
              label="Học hàm / Chức danh"
              data={prefixOptions}
              value={prefix}
              onChange={(v) => v && setPrefix(v)}
              allowDeselect={false}
            />
            <TextInput
              required
              label="Mã nhân sự (NV-NNNN)"
              placeholder="NV-0205"
              value={staffCode}
              onChange={(e) => setStaffCode(e.currentTarget.value)}
              error={submitted && staffCodeInvalid ? 'Mã nhân sự theo định dạng NV-NNNN (ví dụ NV-0205).' : undefined}
            />
          </SimpleGrid>

          <SimpleGrid cols={{ base: 1, sm: 2 }}>
            <TextInput
              required
              label="Họ"
              placeholder="Ví dụ: Nguyễn"
              value={family}
              onChange={(e) => {
                const v = e.currentTarget.value;
                setFamily(v);
                syncSuggestions(role, v, given);
              }}
              error={submitted && familyInvalid ? 'Vui lòng nhập họ.' : undefined}
            />
            <TextInput
              required
              label="Tên đệm và tên"
              placeholder="Ví dụ: Hoàng Nam"
              value={given}
              onChange={(e) => {
                const v = e.currentTarget.value;
                setGiven(v);
                syncSuggestions(role, family, v);
              }}
              error={submitted && givenInvalid ? 'Vui lòng nhập tên đệm và tên.' : undefined}
            />
          </SimpleGrid>

          <Stack gap="xs">
            <Select
              label={role === 'doctor' ? 'Chuyên khoa phụ trách' : 'Khoa công tác'}
              data={SPECIALTIES.map((s) => ({ value: s.code, label: s.display }))}
              value={specialty}
              onChange={(v) => v && setSpecialty(v)}
              searchable
              allowDeselect={false}
            />
            {role === 'doctor' && (
              <Checkbox
                checked={autoSchedule}
                onChange={(e) => setAutoSchedule(e.currentTarget.checked)}
                label="Tự động mở lịch làm việc mẫu (Ca sáng, Ca chiều, Ca tối) & sinh slot 14 ngày tới"
              />
            )}
          </Stack>

          <Divider label="Thông tin đăng nhập Keycloak & MFA" labelPosition="left" />

          <SimpleGrid cols={{ base: 1, sm: 2 }}>
            <TextInput
              required
              label="Tên đăng nhập"
              placeholder="bs.hoangnam"
              value={username}
              onChange={(e) => {
                setUsernameTouched(true);
                setUsername(e.currentTarget.value);
              }}
              error={submitted && usernameInvalid ? 'Tên đăng nhập từ 3–64 ký tự (chữ, số, dấu chấm/gạch).' : undefined}
            />
            <TextInput
              required
              type="email"
              label="Email công vụ"
              placeholder="bs.hoangnam@shp.local"
              value={email}
              onChange={(e) => {
                setEmailTouched(true);
                setEmail(e.currentTarget.value);
              }}
              error={submitted && emailInvalid ? 'Nhập địa chỉ email hợp lệ.' : undefined}
            />
          </SimpleGrid>

          <div>
            <Group justify="space-between" align="flex-end" gap="xs" wrap="wrap">
              <TextInput
                required
                style={{ flex: 1, minWidth: 220 }}
                label="Mật khẩu khởi tạo"
                leftSection={<IconKey size={15} />}
                value={password}
                onChange={(e) => setPassword(e.currentTarget.value)}
                error={submitted && passwordInvalid ? 'Mật khẩu cần tối thiểu 8 ký tự.' : undefined}
              />
              <Group gap={6}>
                <Button
                  type="button"
                  variant="light"
                  leftSection={<IconSparkles size={15} />}
                  onClick={() => setPassword(generateSamplePassword())}
                >
                  Tạo mật khẩu mẫu
                </Button>
                <CopyButton value={password}>
                  {({ copied, copy }) => (
                    <Button
                      type="button"
                      variant="default"
                      leftSection={copied ? <IconCheck size={15} /> : <IconCopy size={15} />}
                      onClick={copy}
                    >
                      {copied ? 'Đã chép' : 'Sao chép'}
                    </Button>
                  )}
                </CopyButton>
              </Group>
            </Group>
          </div>

          <Box
            p="sm"
            style={{
              backgroundColor: 'var(--shp-teal-soft)',
              border: '1px solid var(--shp-hair)',
              borderRadius: 8,
            }}
          >
            <Switch
              checked={requireTotp}
              onChange={(e) => setRequireTotp(e.currentTarget.checked)}
              label="Bắt buộc thiết lập mã QR Google Authenticator (TOTP MFA) ở lần đăng nhập đầu tiên"
              description="Đáp ứng chính sách bảo mật y tế (amr=mfa): nhân viên sẽ quét mã QR TOTP trực tiếp trên màn hình Keycloak khi đăng nhập lần đầu."
            />
          </Box>

          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={props.onClose} disabled={createMut.isPending}>
              Hủy
            </Button>
            <Button type="submit" loading={createMut.isPending} leftSection={<IconUserPlus size={16} />}>
              Tạo nhân sự & Cấp tài khoản
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}

function CreatedStaffQrGuideModal(props: { readonly summary: CreatedStaffSummary; readonly onClose: () => void }) {
  const { summary, onClose } = props;
  return (
    <Modal
      opened
      onClose={onClose}
      size="lg"
      title={
        <Group gap="xs">
          <IconCircleCheck size={20} color="var(--shp-teal)" />
          <Text fw={700}>Đã cấp tài khoản nhân sự & kích hoạt hướng dẫn quét QR TOTP</Text>
        </Group>
      }
    >
      <Stack gap="md">
        <Alert color="teal" variant="light">
          <Text fw={700} size="sm">
            {summary.fullName} · {summary.role === 'doctor' ? 'Bác sĩ' : 'Điều dưỡng'}
            {summary.specialty ? ` (${specialtyName(summary.specialty)})` : ''}
          </Text>
          <Text size="xs" c="dimmed" mt={2}>
            Mã nhân sự: {summary.staffCode} · Hồ sơ FHIR: Practitioner/{summary.practitionerId} · Email: {summary.email}
          </Text>
          {summary.scheduleSummary && (
            <Text size="xs" mt={6} fw={600}>
              {summary.scheduleSummary}
            </Text>
          )}
          {summary.scheduleSkippedNotice && (
            <Text size="xs" mt={6}>
              {summary.scheduleSkippedNotice}
            </Text>
          )}
        </Alert>

        <Box
          p="md"
          style={{
            backgroundColor: 'var(--shp-bg)',
            border: '1px solid var(--shp-hair)',
            borderRadius: 10,
          }}
        >
          <Stack gap="xs">
            <Group justify="space-between" align="center" wrap="wrap">
              <div>
                <Text size="xs" c="dimmed">
                  Tên đăng nhập
                </Text>
                <Text fw={700} ff="monospace">
                  {summary.username}
                </Text>
              </div>
              <CopyButton value={summary.username}>
                {({ copied, copy }) => (
                  <Button
                    size="xs"
                    variant="light"
                    leftSection={copied ? <IconCheck size={14} /> : <IconCopy size={14} />}
                    onClick={copy}
                  >
                    {copied ? 'Đã sao chép username' : 'Sao chép username'}
                  </Button>
                )}
              </CopyButton>
            </Group>
            <Divider />
            <Group justify="space-between" align="center" wrap="wrap">
              <div>
                <Text size="xs" c="dimmed">
                  Mật khẩu khởi tạo
                </Text>
                <Text fw={700} ff="monospace">
                  {summary.password}
                </Text>
              </div>
              <CopyButton value={summary.password}>
                {({ copied, copy }) => (
                  <Button
                    size="xs"
                    variant="light"
                    leftSection={copied ? <IconCheck size={14} /> : <IconCopy size={14} />}
                    onClick={copy}
                  >
                    {copied ? 'Đã sao chép mật khẩu' : 'Sao chép mật khẩu'}
                  </Button>
                )}
              </CopyButton>
            </Group>
          </Stack>
        </Box>

        <Alert
          color="blue"
          variant="light"
          icon={<IconQrcode size={20} />}
          title="Hướng dẫn 3 bước quét mã QR Google Authenticator (TOTP MFA)"
        >
          <Stack gap={6} mt={4}>
            <Text size="sm">
              <strong>Bước 1:</strong> Mở cửa sổ ẩn danh (Incognito) hoặc Đăng xuất, bấm <strong>Đăng nhập</strong> với
              Tên đăng nhập &amp; Mật khẩu vừa tạo.
            </Text>
            <Text size="sm">
              <strong>Bước 2:</strong> Keycloak 26.8 sẽ hiển thị trực tiếp{' '}
              <strong>Mã QR Mobile Authenticator Setup</strong> trên màn hình.
            </Text>
            <Text size="sm">
              <strong>Bước 3:</strong> Mở ứng dụng <strong>Google Authenticator</strong> trên điện thoại, quét mã QR và
              nhập 6 chữ số TOTP để kích hoạt phiên <code>amr=mfa</code>.
            </Text>
          </Stack>
        </Alert>

        <Group justify="flex-end">
          <Button onClick={onClose}>Hoàn tất</Button>
        </Group>
      </Stack>
    </Modal>
  );
}
