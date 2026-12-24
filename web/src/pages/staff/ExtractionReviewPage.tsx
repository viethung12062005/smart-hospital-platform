import {
  Alert,
  Avatar,
  Badge,
  Button,
  Divider,
  Group,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  IconAlertTriangle,
  IconCheck,
  IconChevronLeft,
  IconChevronRight,
  IconDownload,
  IconExternalLink,
  IconFileText,
  IconInfoCircle,
  IconLock,
  IconRefresh,
  IconSearch,
  IconTrash,
  IconUser,
  IconX,
} from '@tabler/icons-react';
import { useQueries, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useParams } from 'react-router-dom';
import {
  getExtractionDetail,
  listExtractions,
  reviewExtraction,
  type ExtractionField,
  type ExtractionStatus,
  type ReviewExtractionInput,
} from '@/api/ai';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { searchEncounters } from '@/api/clinical';
import { fetchDocumentBlob, getDownloadLink, isSameOriginPath, listDocuments } from '@/api/documents';
import { vnDateTime } from '@/api/vnTime';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';
import { usePatientProfilesById, type PatientSummaryProfile } from '@/hooks/useDirectoryNames';
import { useBreakGlass } from '@/pages/clinical/breakGlassSessions';

const statuses: ExtractionStatus[] = ['needs-review', 'accepted', 'rejected', 'failed'];

const DOC_TYPE_META: Readonly<Record<string, { label: string; color: string }>> = {
  '11502-2': { label: 'Kết quả xét nghiệm', color: 'blue' },
  '57833-6': { label: 'Đơn thuốc', color: 'teal' },
  '57133-1': { label: 'Giấy chuyển viện', color: 'violet' },
  lab: { label: 'Kết quả xét nghiệm', color: 'blue' },
  prescription: { label: 'Đơn thuốc', color: 'teal' },
  referral: { label: 'Giấy chuyển viện', color: 'violet' },
};

const FIELD_LABELS: Readonly<Record<string, string>> = {
  glucose: 'Đường huyết lúc đói (Glucose)',
  hba1c: 'HbA1c',
  cholesterol: 'Cholesterol toàn phần',
  ldl: 'LDL-Cholesterol',
  hdl: 'HDL-Cholesterol',
  triglyceride: 'Triglyceride',
  creatinine: 'Creatinine huyết thanh',
  egfr: 'Độ lọc cầu thận (eGFR)',
  urea: 'Ure máu',
  uric_acid: 'Acid Uric máu',
  ast: 'Men gan AST (GOT)',
  alt: 'Men gan ALT (GPT)',
  hemoglobin: 'Hemoglobin (Hb)',
  wbc: 'Bạch cầu (WBC)',
  platelet: 'Tiểu cầu (PLT)',
  blood_pressure: 'Huyết áp',
  heart_rate: 'Nhịp tim',
  temperature: 'Nhiệt độ cơ thể',
  spo2: 'Độ bão hòa oxy (SpO2)',
  medication: 'Tên thuốc',
  medication_name: 'Tên thuốc',
  dosage: 'Liều dùng',
  frequency: 'Tần suất dùng',
  duration: 'Thời gian điều trị',
  route: 'Đường dùng',
  reason: 'Lý do chuyển tuyến',
  urgency: 'Mức độ ưu tiên',
  diagnosis: 'Chẩn đoán lâm sàng',
  department: 'Chuyên khoa tiếp nhận',
  specialty: 'Chuyên khoa tiếp nhận',
  facility: 'Cơ sở y tế chuyển đến',
  notes: 'Ghi chú lâm sàng',
};

const STATUS_COLOR: Readonly<Record<ExtractionStatus, string>> = {
  'needs-review': 'orange',
  accepted: 'teal',
  rejected: 'red',
  failed: 'gray',
};

function docTypeLabel(code: string | null | undefined): string {
  if (!code) return 'Tài liệu y tế';
  return DOC_TYPE_META[code]?.label ?? code;
}

function docTypeColor(code: string | null | undefined): string {
  if (!code) return 'gray';
  return DOC_TYPE_META[code]?.color ?? 'blue';
}

function fieldDisplayName(name: string): string {
  return FIELD_LABELS[name.toLowerCase()] ?? name;
}

function formatPatientSubline(profile: PatientSummaryProfile | undefined): string {
  if (!profile) return '';
  const parts: string[] = [];
  if (profile.mrn) parts.push(`Mã BN: ${profile.mrn}`);
  if (profile.gender) parts.push(profile.gender);
  if (profile.birthDate) {
    parts.push(profile.age !== undefined ? `${profile.birthDate} (${profile.age} tuổi)` : profile.birthDate);
  }
  return parts.join(' · ');
}

function initialsOf(name: string): string {
  const tokens = name.trim().split(/\s+/).filter(Boolean);
  const first = tokens[0];
  const last = tokens[tokens.length - 1];
  if (!first) return 'BN';
  if (tokens.length === 1 || !last) return first.slice(0, 2).toUpperCase();
  return `${first.charAt(0)}${last.charAt(0)}`.toUpperCase();
}

function useDocumentTitlesByPatient(patientIds: readonly string[]): ReadonlyMap<string, string> {
  const uniquePatients = useMemo(() => [...new Set(patientIds.filter(Boolean))].slice(0, 20), [patientIds]);
  const queries = useQueries({
    queries: uniquePatients.map((pid) => ({
      queryKey: ['patient-doc-titles', pid],
      queryFn: () => listDocuments(pid),
      staleTime: 2 * 60_000,
      retry: false,
    })),
  });
  return useMemo(() => {
    const map = new Map<string, string>();
    for (const q of queries) {
      for (const doc of q.data?.items ?? []) {
        if (!doc.id) continue;
        const title = doc.description ?? doc.content?.[0]?.attachment?.title;
        if (title) map.set(doc.id, title);
      }
    }
    return map;
  }, [queries]);
}

function normalizeBbox(
  bbox: [number, number, number, number] | null,
  imgSize: { width: number; height: number } | undefined,
): [number, number, number, number] | undefined {
  if (!bbox) return undefined;
  if (bbox.every((v) => v >= 0 && v <= 1)) return bbox;
  if (imgSize && imgSize.width > 0 && imgSize.height > 0) {
    return [bbox[0] / imgSize.width, bbox[1] / imgSize.height, bbox[2] / imgSize.width, bbox[3] / imgSize.height];
  }
  return undefined;
}

export function ExtractionReviewPage() {
  const { t } = useTranslation();
  const { id } = useParams();
  const client = useQueryClient();
  const [status, setStatus] = useState<ExtractionStatus>('needs-review');
  const [patient, setPatient] = useState('');
  const [keyword, setKeyword] = useState('');
  const [cursor, setCursor] = useState<string>();

  const queue = useQuery({
    queryKey: ['extractions', status, patient, cursor],
    queryFn: () => listExtractions({ status, patient: patient.trim() || undefined, cursor }),
  });

  const rawItems = useMemo(() => queue.data?.items ?? [], [queue.data?.items]);
  const patientIds = useMemo(() => rawItems.map((item) => item.patientId), [rawItems]);
  const patientProfiles = usePatientProfilesById(patientIds);
  const documentTitles = useDocumentTitlesByPatient(patientIds);

  const items = useMemo(() => {
    const q = keyword.trim().toLowerCase();
    if (!q) return rawItems;
    return rawItems.filter((item) => {
      const profile = patientProfiles.get(item.patientId);
      const docTitle = documentTitles.get(item.documentId) ?? '';
      const haystack = [
        profile?.name ?? '',
        profile?.mrn ?? '',
        profile?.phone ?? '',
        item.patientId,
        docTypeLabel(item.docType),
        docTitle,
      ]
        .join(' ')
        .toLowerCase();
      return haystack.includes(q);
    });
  }, [rawItems, keyword, patientProfiles, documentTitles]);

  return (
    <div className="shp-page">
      <PageHeader
        title={t('extraction.title')}
        sub="Kiểm tra danh tính bệnh nhân, đối chiếu tài liệu scan/PDF gốc và xác nhận chỉ số OCR do AI trích xuất trước khi ghi vào bệnh án."
      />
      <Stack gap="md">
        <Card>
          <Group align="flex-end" wrap="wrap" gap="md">
            <Select
              label={t('extraction.status')}
              w={200}
              value={status}
              data={statuses.map((value) => ({ value, label: t(`extraction.${value}`) }))}
              onChange={(v) => {
                if (v) setStatus(v as ExtractionStatus);
                setCursor(undefined);
              }}
              allowDeselect={false}
            />
            <TextInput
              label="Tìm nhanh (Tên BN, Mã BN, Tên phiếu)"
              placeholder="Ví dụ: Nguyễn Thị Lan, BN-2026, Sinh hóa..."
              leftSection={<IconSearch size={15} />}
              w={310}
              value={keyword}
              onChange={(e) => setKeyword(e.currentTarget.value)}
            />
            <TextInput
              label={t('extraction.patient')}
              placeholder="Lọc theo mã định danh BN"
              w={240}
              value={patient}
              onChange={(e) => {
                setPatient(e.currentTarget.value);
                setCursor(undefined);
              }}
            />
            <Button
              variant="default"
              leftSection={<IconRefresh size={15} />}
              loading={queue.isFetching}
              onClick={() => void queue.refetch()}
            >
              Làm mới
            </Button>
          </Group>
        </Card>

        <ProblemAlert error={queue.error} />

        <Card title={`Hàng chờ duyệt (${t(`extraction.${status}`)})`} count={items.length} flush={items.length > 0}>
          {queue.isLoading ? (
            <Loading />
          ) : items.length === 0 ? (
            <EmptyState title="Không có tài liệu nào trong danh sách này">
              <Text size="sm" c="dimmed">
                Khi điều dưỡng hoặc bác sĩ tải phiếu xét nghiệm, đơn thuốc hoặc giấy chuyển viện lên hồ sơ bệnh nhân,
                kết quả OCR sẽ xuất hiện tại đây.
              </Text>
            </EmptyState>
          ) : (
            <>
              <div style={{ overflowX: 'auto' }}>
                <table className="shp-tbl">
                  <thead>
                    <tr>
                      <th>Bệnh nhân</th>
                      <th>Tài liệu cần duyệt</th>
                      <th>Thời gian tải</th>
                      <th>Độ tin cậy OCR</th>
                      <th style={{ textAlign: 'right' }}>Thao tác</th>
                    </tr>
                  </thead>
                  <tbody>
                    {items.map((item) => {
                      const profile = patientProfiles.get(item.patientId);
                      const displayPatient = profile?.name ?? item.patientId;
                      const patientSub = formatPatientSubline(profile);
                      const typeLabel = docTypeLabel(item.docType);
                      const docTitle = documentTitles.get(item.documentId);
                      const isSelected = id === item.id;
                      const lowScore = item.overallConfidence === null || item.overallConfidence < 0.85;
                      const needsCareful = lowScore || !item.suggestedAccept;
                      return (
                        <tr key={item.id} style={isSelected ? { background: 'var(--shp-teal-soft)' } : undefined}>
                          <td>
                            <Group gap="sm" wrap="nowrap">
                              <Avatar
                                radius="xl"
                                size="sm"
                                styles={{
                                  placeholder: { backgroundColor: 'var(--shp-teal-soft)', color: 'var(--shp-teal-d)' },
                                }}
                              >
                                {initialsOf(displayPatient)}
                              </Avatar>
                              <div>
                                <Text fw={600} size="sm">
                                  {displayPatient}
                                </Text>
                                <Text size="xs" c="dimmed">
                                  {patientSub || `Mã BN: ${item.patientId}`}
                                </Text>
                              </div>
                            </Group>
                          </td>
                          <td>
                            <Stack gap={4}>
                              <div>
                                <span
                                  className={`shp-chip shp-chip--${item.docType === '57133-1' ? 'violet' : item.docType === '57833-6' ? 'teal' : 'info'}`}
                                >
                                  {typeLabel}
                                </span>
                              </div>
                              <Link className="shp-link" to={`/staff/extractions/${encodeURIComponent(item.id)}`}>
                                {docTitle ?? `${typeLabel} · ${displayPatient}`}
                              </Link>
                            </Stack>
                          </td>
                          <td style={{ fontVariantNumeric: 'tabular-nums', whiteSpace: 'nowrap' }}>
                            <Text size="sm" c="dimmed">
                              {item.createdAt ? vnDateTime(item.createdAt) : '—'}
                            </Text>
                          </td>
                          <td style={{ whiteSpace: 'nowrap' }}>
                            <Group gap={6} wrap="nowrap">
                              <span className={`shp-chip shp-chip--${lowScore ? 'warn' : 'ok'}`}>
                                {item.overallConfidence === null
                                  ? t('extraction.noScore')
                                  : `${Math.round(item.overallConfidence * 100)}%`}
                              </span>
                              <span className={`shp-chip shp-chip--${needsCareful ? 'warn' : 'teal'}`}>
                                {t(needsCareful ? 'extraction.careful' : 'extraction.suggested')}
                              </span>
                            </Group>
                          </td>
                          <td className="tight" style={{ textAlign: 'right' }}>
                            <Group gap="xs" justify="flex-end" wrap="nowrap">
                              <Button
                                component={Link}
                                to={`/staff/extractions/${encodeURIComponent(item.id)}`}
                                size="xs"
                                variant={isSelected ? 'filled' : 'light'}
                                leftSection={<IconFileText size={14} />}
                              >
                                {isSelected ? 'Đang mở' : 'Mở duyệt'}
                              </Button>
                              <Tooltip label="Xem hồ sơ bệnh án">
                                <Button
                                  component={Link}
                                  to={`/patients/${encodeURIComponent(item.patientId)}`}
                                  size="xs"
                                  variant="default"
                                  leftSection={<IconUser size={14} />}
                                >
                                  Hồ sơ BN
                                </Button>
                              </Tooltip>
                            </Group>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
              {queue.data?.nextCursor && (
                <Group justify="center" p="sm">
                  <Button variant="default" onClick={() => setCursor(queue.data.nextCursor ?? undefined)}>
                    {t('extraction.more')}
                  </Button>
                </Group>
              )}
            </>
          )}
        </Card>

        {id && <Detail key={id} id={id} onDone={() => void client.invalidateQueries({ queryKey: ['extractions'] })} />}
      </Stack>
    </div>
  );
}

function Detail({ id, onDone }: { id: string; onDone: () => void }) {
  const detail = useQuery({ queryKey: ['extraction', id], queryFn: () => getExtractionDetail(id) });
  const pid = detail.data?.patientId;
  const detailPatientIds = useMemo(() => (pid ? [pid] : []), [pid]);
  const profiles = usePatientProfilesById(detailPatientIds, Boolean(pid));
  const docTitles = useDocumentTitlesByPatient(detailPatientIds);

  return (
    <>
      <ProblemAlert error={detail.error} />
      {detail.isLoading && (
        <Card>
          <Loading />
        </Card>
      )}
      {detail.data && (
        <ReviewForm
          key={`${id}:${detail.data.status}`}
          detail={detail.data}
          patientProfile={profiles.get(detail.data.patientId)}
          documentTitle={docTitles.get(detail.data.documentId)}
          onDone={onDone}
        />
      )}
    </>
  );
}

function ReviewForm({
  detail,
  patientProfile,
  documentTitle,
  onDone,
}: {
  detail: Awaited<ReturnType<typeof getExtractionDetail>>;
  patientProfile?: PatientSummaryProfile;
  documentTitle?: string;
  onDone: () => void;
}) {
  const { t } = useTranslation();
  const { user } = useAuth();
  const roles = user?.roles ?? [];
  const isDoctor = roles.includes('doctor');
  const isNurseOnly = roles.includes('nurse') && !isDoctor;
  const isLabDoc = detail.docType === '11502-2' || detail.docType?.toLowerCase() === 'lab';
  const nurseBlockedOnLab = isNurseOnly && isLabDoc;
  const { remainingMs } = useBreakGlass(detail.patientId);
  const inReadOnlyBreakGlass = remainingMs !== undefined;
  const [fields, setFields] = useState<ExtractionField[]>(detail.fields);
  const [encounter, setEncounter] = useState('');
  const [active, setActive] = useState<number>();
  const [activePage, setActivePage] = useState(1);
  const [failedUrl, setFailedUrl] = useState<string>();
  const [blobPreview, setBlobPreview] = useState<{ sourceUrl: string; objectUrl?: string }>();
  const [imgSize, setImgSize] = useState<{ url: string; width: number; height: number }>();
  const [error, setError] = useState<unknown>();
  const [result, setResult] = useState(detail.status);
  const [pending, setPending] = useState(false);
  const lock = useRef(false);
  const attempt = useRef<{ body: string; key: string }>();

  const preview = useQuery({
    queryKey: ['extraction-document', detail.documentId],
    queryFn: () => getDownloadLink(detail.documentId),
    retry: false,
    staleTime: 240000,
  });

  const patientEncounters = useQuery({
    queryKey: ['extraction-patient-encounters', detail.patientId],
    queryFn: () => searchEncounters({ patient: detail.patientId }),
    retry: false,
    staleTime: 60_000,
  });

  const encounterOptions = useMemo(() => {
    const statusLabelMap: Record<string, string> = {
      arrived: 'Đã check-in',
      'in-progress': 'Đang khám',
    };
    const list = patientEncounters.data ?? [];
    return list
      .filter((e) => Boolean(e.id) && (e.status === 'arrived' || e.status === 'in-progress'))
      .map((e) => {
        const when = e.period?.start ? vnDateTime(e.period.start) : 'Không rõ ngày';
        const reason = e.reasonCode?.[0]?.text ?? e.type?.[0]?.text ?? 'Lần khám lâm sàng';
        const st = statusLabelMap[e.status ?? ''] ?? e.status ?? '';
        return { value: e.id!, label: `${when} · ${reason}${st ? ` (${st})` : ''}` };
      });
  }, [patientEncounters.data]);

  const totalPages = Math.max(1, detail.ocr?.pages ?? 1, ...fields.map((f) => f.page));
  const downloadUrl = preview.data?.url;
  const contentType = preview.data?.contentType;
  const needsBlobFetch = Boolean(downloadUrl && (isSameOriginPath(downloadUrl) || /^https?:\/\//i.test(downloadUrl)));

  useEffect(() => {
    if (!downloadUrl || !needsBlobFetch) {
      return;
    }
    const controller = new AbortController();
    let createdObjectUrl: string | undefined;
    fetchDocumentBlob(downloadUrl, contentType || 'application/pdf', controller.signal)
      .then((blob) => {
        if (controller.signal.aborted) return;
        if (typeof URL.createObjectURL === 'function') {
          createdObjectUrl = URL.createObjectURL(blob);
          setBlobPreview({ sourceUrl: downloadUrl, objectUrl: createdObjectUrl });
        } else {
          setBlobPreview({ sourceUrl: downloadUrl, objectUrl: downloadUrl });
        }
      })
      .catch(() => {
        if (controller.signal.aborted) return;
        setFailedUrl(downloadUrl);
        setBlobPreview({ sourceUrl: downloadUrl });
      });
    return () => {
      controller.abort();
      if (createdObjectUrl && typeof URL.revokeObjectURL === 'function') {
        URL.revokeObjectURL(createdObjectUrl);
      }
    };
  }, [downloadUrl, contentType, needsBlobFetch]);

  const isImage = contentType?.toLowerCase().startsWith('image/') ?? false;
  const loadFailed = Boolean(downloadUrl && failedUrl === downloadUrl);
  const isBlobLoading = Boolean(needsBlobFetch && !loadFailed && blobPreview?.sourceUrl !== downloadUrl);
  const previewUrl = needsBlobFetch
    ? blobPreview && blobPreview.sourceUrl === downloadUrl
      ? blobPreview.objectUrl
      : undefined
    : downloadUrl?.startsWith('blob:')
      ? downloadUrl
      : undefined;
  const activeImgSize = imgSize && imgSize.url === previewUrl ? imgSize : undefined;
  const pdfSrc = previewUrl ? `${previewUrl.split('#')[0]}#page=${activePage}` : undefined;
  const previewTitle = preview.data?.fileName || t('extraction.preview');
  const openHref = previewUrl || (downloadUrl && /^https?:\/\//i.test(downloadUrl) ? downloadUrl : undefined);
  const displayPatientName = patientProfile?.name ?? detail.patientId;
  const patientSubline = formatPatientSubline(patientProfile);

  function update(index: number, patch: Partial<ExtractionField>) {
    setFields((previous) => previous.map((f, i) => (i === index ? { ...f, ...patch } : f)));
  }

  async function submit(decision: 'accepted' | 'rejected') {
    if (lock.current) return;
    lock.current = true;
    setPending(true);
    setError(undefined);
    const body: ReviewExtractionInput = {
      decision,
      fields: fields.map(({ name, value, unit }) => ({ name, value, unit })),
      ...(encounter.trim() ? { encounterId: encounter.trim() } : {}),
    };
    const serialized = JSON.stringify(body);
    if (!attempt.current || attempt.current.body !== serialized)
      attempt.current = { body: serialized, key: newIdempotencyKey() };
    try {
      const response = await reviewExtraction(detail.id, body, attempt.current.key);
      setResult(response.status);
      notifications.show({
        color: decision === 'accepted' ? 'teal' : 'gray',
        message:
          decision === 'accepted'
            ? `Đã phê duyệt và lưu dữ liệu trích xuất vào hồ sơ của ${displayPatientName}.`
            : 'Đã từ chối bản trích xuất này.',
      });
      onDone();
    } catch (e) {
      setError(e);
      if (isClientError(e)) attempt.current = undefined;
    } finally {
      lock.current = false;
      setPending(false);
    }
  }

  return (
    <Card
      title="Đối chiếu tài liệu gốc & phê duyệt chỉ số trích xuất"
      actions={
        <Button component={Link} to="/staff/extractions" variant="default" size="xs">
          {t('common.close')}
        </Button>
      }
    >
      <Stack gap="md">
        <Group justify="space-between" align="center" wrap="wrap" gap="md">
          <Group gap="md" wrap="nowrap">
            <Avatar
              radius="xl"
              size="lg"
              styles={{ placeholder: { backgroundColor: 'var(--shp-teal-soft)', color: 'var(--shp-teal-d)' } }}
            >
              {initialsOf(displayPatientName)}
            </Avatar>
            <div>
              <Group gap="xs" align="center" wrap="wrap">
                <Text fw={700} size="lg" component="h2" style={{ margin: 0 }}>
                  {displayPatientName}
                </Text>
                <Badge size="sm" variant="filled" color={STATUS_COLOR[result]}>
                  <p style={{ margin: 0 }}>{t(`extraction.${result}`)}</p>
                </Badge>
                <Badge size="sm" variant="light" color={docTypeColor(detail.docType)}>
                  {docTypeLabel(detail.docType)}
                </Badge>
                <Badge size="sm" variant="outline" color={(detail.overallConfidence ?? 0) >= 0.85 ? 'teal' : 'orange'}>
                  {detail.overallConfidence === null
                    ? t('extraction.noScore')
                    : `OCR ${Math.round(detail.overallConfidence * 100)}%`}
                </Badge>
                {detail.ocr?.engine && (
                  <Badge size="sm" variant="light" color="gray">
                    Engine: {detail.ocr.engine}
                  </Badge>
                )}
              </Group>
              <Text size="sm" c="dimmed" mt={2}>
                {patientSubline || `Mã bệnh nhân: ${detail.patientId}`}
                {patientProfile?.phone ? ` · SĐT: ${patientProfile.phone}` : ''}
              </Text>
              <Text size="xs" c="dimmed" mt={2}>
                {documentTitle ? `${documentTitle} · ` : ''}
                {preview.data?.fileName ? `Tệp: ${preview.data.fileName} · ` : ''}
                Tải lên: {detail.createdAt ? vnDateTime(detail.createdAt) : '—'}
              </Text>
            </div>
          </Group>
          <Button
            component={Link}
            to={`/patients/${encodeURIComponent(detail.patientId)}`}
            variant="light"
            size="sm"
            leftSection={<IconUser size={16} />}
          >
            Mở hồ sơ bệnh án
          </Button>
        </Group>

        <Divider />

        {error instanceof ApiError && error.status === 422 ? (
          <Alert color="red" role="alert" icon={<IconAlertTriangle size={18} />}>
            {error.code}: {error.message}
          </Alert>
        ) : error instanceof ApiError && error.status === 409 ? (
          <Alert color="orange" role="alert" icon={<IconAlertTriangle size={18} />}>
            {t('extraction.conflict')}
          </Alert>
        ) : (
          <ProblemAlert error={error} />
        )}

        <SimpleGrid cols={{ base: 1, lg: 2 }} spacing="lg">
          <Stack gap="sm">
            <Group justify="space-between" align="center" wrap="wrap" gap="xs">
              <Text fw={600} size="sm" component="h3" style={{ margin: 0 }}>
                {t('extraction.preview')}
              </Text>
              {openHref && (
                <Group gap={6} wrap="nowrap">
                  <Button
                    component="a"
                    href={openHref}
                    target="_blank"
                    rel="noreferrer"
                    size="xs"
                    variant="light"
                    leftSection={<IconExternalLink size={14} />}
                  >
                    Mở tab mới
                  </Button>
                  <Button
                    component="a"
                    href={openHref}
                    download={preview.data?.fileName || 'document.pdf'}
                    size="xs"
                    variant="default"
                    leftSection={<IconDownload size={14} />}
                  >
                    Tải tệp gốc
                  </Button>
                </Group>
              )}
            </Group>
            <Group justify="center" align="center" gap="xs">
              <Button
                size="xs"
                variant="default"
                leftSection={<IconChevronLeft size={14} />}
                disabled={activePage <= 1}
                onClick={() => setActivePage((current) => Math.max(1, current - 1))}
              >
                {t('extraction.prevPage')}
              </Button>
              <Text size="xs" fw={500} style={{ fontVariantNumeric: 'tabular-nums', whiteSpace: 'nowrap' }}>
                {t('extraction.page')} {activePage} / {totalPages}
              </Text>
              <Button
                size="xs"
                variant="default"
                rightSection={<IconChevronRight size={14} />}
                disabled={activePage >= totalPages}
                onClick={() => setActivePage((current) => Math.min(totalPages, current + 1))}
              >
                {t('extraction.nextPage')}
              </Button>
            </Group>

            <div
              style={{
                position: 'relative',
                minHeight: 540,
                aspectRatio: '3 / 4',
                background: '#f3f5f6',
                border: '1px solid var(--shp-hair)',
                borderRadius: 8,
                overflow: 'hidden',
              }}
            >
              {preview.isPending || (isBlobLoading && !loadFailed) ? (
                <Stack align="center" justify="center" h="100%" p="xl">
                  <Loading />
                  <Text size="sm" c="dimmed">
                    {t('common.loading')}
                  </Text>
                </Stack>
              ) : previewUrl && !loadFailed ? (
                isImage ? (
                  <img
                    src={previewUrl}
                    alt={previewTitle}
                    onLoad={(e) =>
                      setImgSize({
                        url: previewUrl,
                        width: e.currentTarget.naturalWidth,
                        height: e.currentTarget.naturalHeight,
                      })
                    }
                    onError={() => downloadUrl && setFailedUrl(downloadUrl)}
                    style={{ width: '100%', height: '100%', objectFit: 'fill', display: 'block' }}
                  />
                ) : (
                  <iframe
                    key={pdfSrc}
                    src={pdfSrc}
                    title={previewTitle}
                    onError={() => downloadUrl && setFailedUrl(downloadUrl)}
                    style={{ width: '100%', height: '100%', border: 0, display: 'block' }}
                  />
                )
              ) : (
                <Stack align="center" justify="center" h="100%" p="xl" gap="sm">
                  <IconFileText size={38} color="var(--shp-muted)" />
                  <Text fw={600} size="sm">
                    {t('extraction.fallback')}
                  </Text>
                  <Text size="xs" c="dimmed" ta="center" maw={340}>
                    {preview.error instanceof ApiError
                      ? preview.error.message
                      : 'Trình duyệt không thể nhúng trực tiếp tài liệu này. Hãy bấm Mở tệp hoặc Thử lại.'}
                  </Text>
                  <Group gap="xs">
                    <Button
                      size="xs"
                      variant="default"
                      leftSection={<IconRefresh size={14} />}
                      onClick={() => {
                        setFailedUrl(undefined);
                        void preview.refetch();
                      }}
                    >
                      {t('common.retry')}
                    </Button>
                    {downloadUrl && /^https?:\/\//i.test(downloadUrl) && (
                      <Button
                        component="a"
                        href={downloadUrl}
                        target="_blank"
                        rel="noreferrer"
                        size="xs"
                        variant="light"
                        leftSection={<IconExternalLink size={14} />}
                      >
                        {t('extraction.preview')}
                      </Button>
                    )}
                  </Group>
                </Stack>
              )}

              <div style={{ position: 'absolute', inset: 0, pointerEvents: 'none', zIndex: 1 }}>
                {fields.map((field, index) => {
                  const box = field.page === activePage ? normalizeBbox(field.bbox, activeImgSize) : undefined;
                  return (
                    box && (
                      <button
                        key={index}
                        type="button"
                        aria-label={`${t('extraction.highlight')} ${field.name}`}
                        aria-pressed={active === index}
                        onFocus={() => setActive(index)}
                        onMouseEnter={() => setActive(index)}
                        onClick={() => setActive(index)}
                        style={{
                          position: 'absolute',
                          left: `${box[0] * 100}%`,
                          top: `${box[1] * 100}%`,
                          width: `${box[2] * 100}%`,
                          height: `${box[3] * 100}%`,
                          border: `2px solid ${active === index ? '#d9480f' : '#0f6d62'}`,
                          borderRadius: 4,
                          background: active === index ? 'rgba(255, 146, 43, 0.28)' : 'rgba(15, 109, 98, 0.14)',
                          pointerEvents: 'auto',
                          cursor: 'pointer',
                        }}
                      />
                    )
                  );
                })}
              </div>
            </div>
          </Stack>

          <Stack gap="sm">
            <Group justify="space-between" align="center">
              <Text fw={600} size="sm" component="h3" style={{ margin: 0 }}>
                Chỉ số AI bóc tách ({fields.length} trường)
              </Text>
              <Text size="xs" c="dimmed">
                Bấm vào từng chỉ số để tô sáng vùng OCR tương ứng
              </Text>
            </Group>

            {fields.length === 0 ? (
              <EmptyState title="Không có trường dữ liệu nào được trích xuất" />
            ) : (
              <div style={{ border: '1px solid var(--shp-hair)', borderRadius: 8, overflow: 'hidden' }}>
                {fields.map((field, index) => {
                  const isLow = field.confidence < 0.85;
                  const isActive = active === index;
                  return (
                    <div
                      key={index}
                      onClick={() => {
                        setActive(index);
                        setActivePage(field.page);
                      }}
                      onMouseEnter={() => {
                        setActive(index);
                        setActivePage(field.page);
                      }}
                      onFocus={() => {
                        setActive(index);
                        setActivePage(field.page);
                      }}
                      style={{
                        padding: '14px 16px',
                        borderBottom: index === fields.length - 1 ? 'none' : '1px solid var(--shp-hair)',
                        background: isActive ? 'var(--shp-teal-soft)' : isLow ? 'var(--shp-warn-soft)' : '#fff',
                        transition: 'background-color 120ms ease',
                      }}
                    >
                      <Group justify="space-between" align="center" mb={8} wrap="wrap" gap="xs">
                        <div>
                          <Text fw={600} size="sm" component="span">
                            {fieldDisplayName(field.name)}
                          </Text>
                          {fieldDisplayName(field.name) !== field.name && (
                            <Text size="xs" c="dimmed" component="span" ml={6}>
                              ({field.name})
                            </Text>
                          )}
                        </div>
                        <Group gap={6}>
                          <Badge size="sm" color={isLow ? 'orange' : 'teal'}>
                            {Math.round(field.confidence * 100)}%
                          </Badge>
                          {isLow && (
                            <Badge size="sm" variant="light" color="orange">
                              {t('extraction.low')}
                            </Badge>
                          )}
                          {totalPages > 1 && (
                            <Badge size="sm" variant="light" color="gray">
                              {t('extraction.page')} {field.page}
                            </Badge>
                          )}
                          {result === 'needs-review' && !inReadOnlyBreakGlass && fields.length > 1 && (
                            <Button
                              type="button"
                              size="compact-xs"
                              color="red"
                              variant="subtle"
                              leftSection={<IconTrash size={12} />}
                              aria-label={`Bỏ trường ${field.name}`}
                              onClick={(ev) => {
                                ev.stopPropagation();
                                setFields((prev) => prev.filter((_, i) => i !== index));
                                setActive(undefined);
                              }}
                            >
                              Bỏ trường
                            </Button>
                          )}
                        </Group>
                      </Group>

                      <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
                        <div style={{ gridColumn: 'span 2' }}>
                          <TextInput
                            size="sm"
                            label={t('extraction.value')}
                            aria-label={`${t('extraction.value')} ${field.name}`}
                            value={String(field.value ?? '')}
                            onChange={(e) => update(index, { value: e.currentTarget.value })}
                            disabled={result !== 'needs-review'}
                          />
                        </div>
                        <TextInput
                          size="sm"
                          label={t('extraction.unit')}
                          aria-label={`${t('extraction.unit')} ${field.name}`}
                          placeholder="vd: mmol/L, mg/dL"
                          value={field.unit ?? ''}
                          onChange={(e) => update(index, { unit: e.currentTarget.value || null })}
                          disabled={result !== 'needs-review'}
                        />
                      </SimpleGrid>
                    </div>
                  );
                })}
              </div>
            )}

            <Divider my={4} />

            {encounterOptions.length > 0 ? (
              <Select
                label={t('extraction.encounter')}
                placeholder="Chọn lần khám của bệnh nhân để gắn chỉ số (không bắt buộc)"
                data={encounterOptions}
                value={encounter || null}
                onChange={(v) => setEncounter(v ?? '')}
                clearable
                searchable
                disabled={result !== 'needs-review'}
              />
            ) : (
              <TextInput
                label={t('extraction.encounter')}
                placeholder="Để trống nếu không cần gắn vào lần khám cụ thể"
                value={encounter}
                onChange={(e) => setEncounter(e.currentTarget.value)}
                disabled={result !== 'needs-review'}
              />
            )}

            {nurseBlockedOnLab && result === 'needs-review' && (
              <Alert color="blue" variant="light" icon={<IconInfoCircle size={16} />}>
                Kết quả xét nghiệm (Observation cận lâm sàng) cần được Bác sĩ điều trị trực tiếp phê duyệt để lưu vào hồ
                sơ bệnh án. Điều dưỡng có thể đối chiếu trước hoặc bấm Từ chối nếu bản scan không hợp lệ.
              </Alert>
            )}

            {inReadOnlyBreakGlass && (
              <Alert color="orange" variant="light" icon={<IconLock size={16} />}>
                Bạn đang xem hồ sơ qua phiên Truy cập khẩn cấp (Break-Glass) ở chế độ chỉ đọc nên không thể phê duyệt
                hoặc từ chối trích xuất.
              </Alert>
            )}

            {!inReadOnlyBreakGlass && (
              <Group justify="flex-end" mt="xs">
                <Button
                  color="red"
                  variant="outline"
                  leftSection={<IconX size={16} />}
                  disabled={pending || result !== 'needs-review'}
                  onClick={() => void submit('rejected')}
                >
                  {t('extraction.reject')}
                </Button>
                <Tooltip
                  label="Chỉ Bác sĩ điều trị mới có quyền phê duyệt lưu kết quả xét nghiệm vào bệnh án"
                  disabled={!nurseBlockedOnLab}
                >
                  <span>
                    <Button
                      color="teal"
                      leftSection={<IconCheck size={16} />}
                      loading={pending}
                      disabled={pending || result !== 'needs-review' || nurseBlockedOnLab}
                      onClick={() => void submit('accepted')}
                    >
                      {t('extraction.accept')}
                    </Button>
                  </span>
                </Tooltip>
              </Group>
            )}
          </Stack>
        </SimpleGrid>
      </Stack>
    </Card>
  );
}
