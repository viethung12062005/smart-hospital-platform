import { Alert, Anchor, Badge, Box, Button, Divider, Group, Modal, Stack, Text } from '@mantine/core';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';

import { summarizePatient, SUMMARY_SECTIONS, type PatientAiSummaryResult, type PatientSummaryItem } from '@/api/ai';

import { getPatientSummary, searchEncounters } from '@/api/clinical';

import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';

import {
  parseSummarySource,
  readSummarySource,
  type SummarySource,
  type SummarySourceRecord,
} from '@/api/summarySources';

import { conceptText, formatDateTime, refId } from '@/api/fhir';
import { conditionCodeDisplay } from '@/api/terminology';

import { Card, EmptyState, Loading, ProblemAlert } from '@/components/ui';
import { formatObservationLabel, formatObservationReading } from './vitals';

function friendlySourceLabel(source: SummarySource): string {
  switch (source.type) {
    case 'Condition':
      return 'Xem chẩn đoán gốc';
    case 'Encounter':
      return 'Mở phiếu khám';
    case 'Observation':
      return 'Xem chỉ số gốc';
    case 'AllergyIntolerance':
      return 'Xem dị ứng gốc';
  }
}

export function PatientAiSummary({ patientId }: { readonly patientId: string }) {
  const { t } = useTranslation();
  const requestKey = useRef<string>();
  const inFlight = useRef(false);

  const [selected, setSelected] = useState<SummarySource>();

  const summary = useMutation({
    mutationFn: (key: string) => summarizePatient(patientId, key),

    retry: false,
    gcTime: 0,

    onSuccess: () => {
      requestKey.current = undefined;
    },

    onError: (error) => {
      if (isClientError(error)) {
        requestKey.current = undefined;
      }
    },

    onSettled: () => {
      inFlight.current = false;
    },
  });

  function generate() {
    if (inFlight.current) return;

    requestKey.current ??= newIdempotencyKey();
    inFlight.current = true;

    summary.mutate(requestKey.current);
  }

  const consentRefused =
    summary.isError && summary.error instanceof ApiError && summary.error.code === 'consent-required';
  const outage = summary.isError && !isClientError(summary.error);

  const structured = useQuery({
    queryKey: ['ai-summary-structured-fallback', patientId],
    queryFn: () => loadStructuredFallback(patientId),
    enabled: outage,
    retry: false,
    staleTime: 0,
    gcTime: 0,
  });

  const result = outage ? structured.data : summary.data;
  const showResult = Boolean(result) && !summary.isPending && (!summary.isError || outage);
  const problem = consentRefused ? null : outage ? structured.error : summary.error;

  const fallback = result?.mode === 'structured-timeline';

  const sections = SUMMARY_SECTIONS.map((name) => ({
    name,
    items: (result?.sections[name] ?? []).filter(
      (item) =>
        item.text.trim().length > 0 &&
        item.sources.length > 0 &&
        item.sources.every((ref) => parseSummarySource(ref) !== undefined),
    ),
  }));

  const hasItems = sections.some((section) => section.items.length > 0);

  return (
    <Card
      title={t('aiSummary.title')}
      actions={
        <Button size="xs" loading={summary.isPending} disabled={summary.isPending} onClick={generate}>
          {summary.isError ? t('common.retry') : result ? t('aiSummary.refresh') : t('aiSummary.generate')}
        </Button>
      }
    >
      <Stack gap="md">
        {consentRefused && (
          <Alert color="yellow" role="alert" title={t('aiSummary.consentRequiredTitle')}>
            {t('aiSummary.consentRequiredBody')}
          </Alert>
        )}
        <ProblemAlert error={problem} />

        {!result && !summary.isPending && !summary.isError && (
          <Text size="sm" c="dimmed">
            {t('aiSummary.hint')}
          </Text>
        )}

        {(summary.isPending || (outage && structured.isLoading)) && <Loading />}

        {result && showResult && (
          <>
            <Alert
              color={fallback ? 'gray' : 'blue'}
              title={fallback ? t('aiSummary.fallbackLabel') : t('aiSummary.aiLabel')}
            >
              {fallback ? t('aiSummary.fallbackHint') : t('aiSummary.reviewHint')}
            </Alert>

            <Text size="xs" c="dimmed">
              {t('aiSummary.generatedAt')}: {formatDateTime(result.generatedAt)}
            </Text>

            {!hasItems && <EmptyState title={t('common.noData')} />}

            {sections.map(({ name, items }) =>
              items.length === 0 ? null : (
                <section key={name}>
                  <Text fw={600} mb={6}>
                    {t(`aiSummary.sections.${name}`)}
                  </Text>

                  <Stack gap="sm">
                    {items.map((item, index) => (
                      <div key={`${name}-${index}`}>
                        <Text size="sm">
                          <CitedText item={item} onSelect={setSelected} />
                        </Text>

                        {item.time && (
                          <Text size="xs" c="dimmed">
                            {formatDateTime(item.time)}
                          </Text>
                        )}

                        <Group gap="xs" mt={4}>
                          <Text size="xs" c="dimmed">
                            {t('aiSummary.sources')}:
                          </Text>

                          {[...new Set(item.sources)].map((ref) => {
                            const source = parseSummarySource(ref);

                            if (!source) return null;

                            return source.type === 'Encounter' ? (
                              <Anchor
                                key={ref}
                                component={Link}
                                to={`/encounters/${source.id}`}
                                size="xs"
                                aria-label={ref}
                              >
                                {friendlySourceLabel(source)}
                              </Anchor>
                            ) : (
                              <Anchor
                                key={ref}
                                component="button"
                                type="button"
                                size="xs"
                                aria-label={ref}
                                onClick={() => setSelected(source)}
                              >
                                {friendlySourceLabel(source)}
                              </Anchor>
                            );
                          })}
                        </Group>
                      </div>
                    ))}
                  </Stack>
                </section>
              ),
            )}
          </>
        )}
      </Stack>

      {selected && (
        <SourceDialog
          key={`${selected.type}/${selected.id}`}
          patientId={patientId}
          source={selected}
          onClose={() => setSelected(undefined)}
        />
      )}
    </Card>
  );
}

/** Structured view built from records the user may already read, used when AI4 is unavailable. */
async function loadStructuredFallback(patientId: string): Promise<PatientAiSummaryResult> {
  const [records, encounters] = await Promise.all([
    getPatientSummary(patientId),
    searchEncounters({ patient: `Patient/${patientId}` }),
  ]);

  const item = (text: string, ref: string, time?: string): PatientSummaryItem => ({
    text: text || ref,
    sources: [ref],
    ...(time ? { time } : {}),
  });

  const seenConditions = new Set<string>();
  const dedupedConditions = records.conditions.filter((c) => {
    if (!c.id) return false;
    const label = conceptText(c.code).trim().toLowerCase();
    if (!label || seenConditions.has(label)) return false;
    seenConditions.add(label);
    return true;
  });

  return {
    generatedAt: new Date().toISOString(),
    label: '',
    mode: 'structured-timeline',
    sections: {
      chronicConditions: dedupedConditions.map((c) => item(conceptText(c.code), `Condition/${c.id}`, c.recordedDate)),
      allergies: records.allergies
        .filter((a) => a.id)
        .map((a) => item(conceptText(a.code), `AllergyIntolerance/${a.id}`, a.recordedDate)),
      recentVisits: encounters
        .filter((e) => e.id)
        .slice(0, 5)
        .map((e) =>
          item(
            conceptText(e.reasonCode?.[0]) || conceptText(e.type?.[0]) || 'Khám lâm sàng ngoại trú',
            `Encounter/${e.id}`,
            e.period?.start,
          ),
        ),
      abnormalResults: records.vitals
        .filter((o) => o.id && (o.interpretation?.length ?? 0) > 0)
        .map((o) => item(conceptText(o.code), `Observation/${o.id}`, o.effectiveDateTime ?? o.issued)),
    },
  };
}

/** Render [n] markers in the text as links or buttons to the matching validated source; never as HTML. */
function CitedText({
  item,
  onSelect,
}: {
  readonly item: PatientSummaryItem;
  readonly onSelect: (source: SummarySource) => void;
}) {
  const parts = item.text.split(/(\[\d{1,3}\])/);

  return (
    <>
      {parts.map((part, i) => {
        const marker = /^\[(\d{1,3})\]$/.exec(part);
        const ref = marker ? item.sources[Number(marker[1]) - 1] : undefined;
        const source = ref ? parseSummarySource(ref) : undefined;

        if (!source) return part;

        return source.type === 'Encounter' ? (
          <Anchor key={i} component={Link} to={`/encounters/${source.id}`} aria-label={`${part} ${ref}`}>
            {part}
          </Anchor>
        ) : (
          <Anchor
            key={i}
            component="button"
            type="button"
            aria-label={`${part} ${ref}`}
            onClick={() => onSelect(source)}
          >
            {part}
          </Anchor>
        );
      })}
    </>
  );
}

const CONDITION_STATUS_VI: Record<string, { label: string; tone: string }> = {
  active: { label: 'Đang tiến triển / Đang theo dõi', tone: 'warn' },
  recurrence: { label: 'Tái phát', tone: 'danger' },
  relapse: { label: 'Tái phát', tone: 'danger' },
  inactive: { label: 'Tạm ngưng theo dõi', tone: 'muted' },
  remission: { label: 'Thuyên giảm', tone: 'ok' },
  resolved: { label: 'Đã khỏi / Đã ổn định', tone: 'ok' },
};

const VERIFICATION_STATUS_VI: Record<string, string> = {
  confirmed: 'Chẩn đoán xác định',
  provisional: 'Chẩn đoán sơ bộ',
  differential: 'Chẩn đoán phân biệt',
  unconfirmed: 'Chưa xác nhận',
  refuted: 'Đã loại trừ',
  'entered-in-error': 'Ghi nhầm',
};

const CONDITION_CATEGORY_VI: Record<string, string> = {
  'encounter-diagnosis': 'Chẩn đoán trong lần khám',
  'problem-list-item': 'Bệnh nền / Bệnh mạn tính',
};

const ALLERGY_CRITICALITY_VI: Record<string, { label: string; tone: string }> = {
  high: { label: 'Nguy cơ cao (Cần đặc biệt lưu ý)', tone: 'danger' },
  low: { label: 'Nguy cơ thấp', tone: 'info' },
  'unable-to-assess': { label: 'Chưa đánh giá được mức độ', tone: 'muted' },
};

const INTERPRETATION_VI: Record<string, { label: string; tone: string }> = {
  H: { label: 'Cao hơn ngưỡng tham chiếu', tone: 'warn' },
  HH: { label: 'Cao nguy kịch', tone: 'danger' },
  L: { label: 'Thấp hơn ngưỡng tham chiếu', tone: 'warn' },
  LL: { label: 'Thấp nguy kịch', tone: 'danger' },
  N: { label: 'Trong giới hạn bình thường', tone: 'ok' },
  A: { label: 'Bất thường', tone: 'warn' },
};

function sourceKindMeta(type: SummarySource['type']): { label: string; color: string; codeSystemLabel: string } {
  switch (type) {
    case 'Condition':
      return { label: 'Chẩn đoán lâm sàng', color: 'teal', codeSystemLabel: 'Mã ICD-10' };
    case 'AllergyIntolerance':
      return { label: 'Tiền sử dị ứng', color: 'red', codeSystemLabel: 'Mã dị nguyên' };
    case 'Observation':
      return { label: 'Chỉ số sinh hiệu / Xét nghiệm', color: 'blue', codeSystemLabel: 'Mã LOINC' };
    case 'Encounter':
      return { label: 'Lần khám', color: 'teal', codeSystemLabel: 'Mã' };
  }
}

function extractPrimaryCode(record: SummarySourceRecord): string | undefined {
  return record.code?.coding?.[0]?.code;
}

function SourceDialog({
  patientId,
  source,
  onClose,
}: {
  readonly patientId: string;
  readonly source: SummarySource;
  readonly onClose: () => void;
}) {
  const { t, i18n } = useTranslation();

  const record = useQuery({
    queryKey: ['ai-summary-source', patientId, source.type, source.id],

    queryFn: ({ signal }) => readSummarySource(patientId, source, signal),

    retry: false,
    staleTime: 0,
    gcTime: 0,
  });

  const data = record.data;
  const meta = sourceKindMeta(source.type);
  const codeValue = data ? extractPrimaryCode(data) : undefined;
  const encounterId =
    data && (data.resourceType === 'Condition' || data.resourceType === 'Observation')
      ? refId(data.encounter?.reference)
      : undefined;
  const recordTitle =
    data?.resourceType === 'Condition'
      ? conditionCodeDisplay(data.code, i18n.language)
      : data?.resourceType === 'Observation'
        ? formatObservationLabel(data, t)
        : data
          ? conceptText(data.code)
          : '';

  return (
    <Modal opened onClose={onClose} title={t('aiSummary.sourceTitle')} size="lg" centered>
      <Stack gap="md">
        {record.isLoading && <Loading />}

        <ProblemAlert error={record.error} />

        {data && !record.error && (
          <>
            <Box
              p="md"
              style={{
                backgroundColor: 'var(--shp-bg)',
                border: '1px solid var(--shp-hair)',
                borderRadius: '8px',
              }}
            >
              <Group justify="space-between" gap="xs" mb={6} wrap="wrap">
                <Badge color={meta.color} variant="light">
                  {meta.label}
                </Badge>
                {codeValue && (
                  <Badge color="gray" variant="outline">
                    {meta.codeSystemLabel}: {codeValue}
                  </Badge>
                )}
              </Group>
              <Text fw={700} size="lg">
                {recordTitle || 'Bản ghi lâm sàng'}
              </Text>
            </Box>

            {data.resourceType === 'Condition' && (
              <dl className="shp-kv">
                <dt>Tình trạng lâm sàng</dt>
                <dd>
                  {(() => {
                    const raw = data.clinicalStatus?.coding?.[0]?.code ?? conceptText(data.clinicalStatus);
                    const mapped = raw ? CONDITION_STATUS_VI[raw.toLowerCase()] : undefined;
                    return mapped ? (
                      <span className={`shp-chip shp-chip--${mapped.tone}`}>
                        <span className="dot" />
                        {mapped.label}
                      </span>
                    ) : (
                      raw || 'Đang theo dõi'
                    );
                  })()}
                </dd>

                {data.verificationStatus && (
                  <>
                    <dt>Mức độ xác định</dt>
                    <dd>
                      {(() => {
                        const raw = data.verificationStatus?.coding?.[0]?.code ?? conceptText(data.verificationStatus);
                        return (raw && VERIFICATION_STATUS_VI[raw.toLowerCase()]) ?? (raw || '—');
                      })()}
                    </dd>
                  </>
                )}

                {data.category?.[0] && (
                  <>
                    <dt>Phân loại bệnh lý</dt>
                    <dd>
                      {(() => {
                        const raw = data.category?.[0]?.coding?.[0]?.code ?? conceptText(data.category?.[0]);
                        return (raw && CONDITION_CATEGORY_VI[raw.toLowerCase()]) ?? (raw || '—');
                      })()}
                    </dd>
                  </>
                )}

                {(data.recordedDate || data.onsetDateTime) && (
                  <>
                    <dt>Thời điểm ghi nhận</dt>
                    <dd>{formatDateTime(data.recordedDate ?? data.onsetDateTime)}</dd>
                  </>
                )}

                {data.note && data.note.length > 0 && (
                  <>
                    <dt>Ghi chú của bác sĩ</dt>
                    <dd>
                      {data.note
                        .map((n) => n.text)
                        .filter(Boolean)
                        .join(' · ')}
                    </dd>
                  </>
                )}

                {encounterId && (
                  <>
                    <dt>Phiếu khám gốc</dt>
                    <dd>
                      <Anchor component={Link} to={`/encounters/${encounterId}`} size="sm" onClick={onClose}>
                        Mở phiếu khám ghi nhận chẩn đoán này
                      </Anchor>
                    </dd>
                  </>
                )}
              </dl>
            )}

            {data.resourceType === 'AllergyIntolerance' && (
              <dl className="shp-kv">
                <dt>Mức độ nguy hiểm</dt>
                <dd>
                  {(() => {
                    const mapped = data.criticality ? ALLERGY_CRITICALITY_VI[data.criticality] : undefined;
                    return mapped ? (
                      <span className={`shp-chip shp-chip--${mapped.tone}`}>
                        <span className="dot" />
                        {mapped.label}
                      </span>
                    ) : (
                      data.criticality || 'Chưa đánh giá'
                    );
                  })()}
                </dd>

                {data.clinicalStatus && (
                  <>
                    <dt>Tình trạng hiệu lực</dt>
                    <dd>
                      {(() => {
                        const raw = data.clinicalStatus?.coding?.[0]?.code ?? conceptText(data.clinicalStatus);
                        return raw === 'active'
                          ? 'Đang có hiệu lực cảnh báo'
                          : raw === 'resolved'
                            ? 'Đã hết dị ứng'
                            : raw || '—';
                      })()}
                    </dd>
                  </>
                )}

                {data.reaction && data.reaction.length > 0 && (
                  <>
                    <dt>Biểu hiện phản ứng</dt>
                    <dd>
                      {data.reaction
                        .flatMap((r) => (r.manifestation ?? []).map((m) => conceptText(m)))
                        .filter(Boolean)
                        .join(', ') || '—'}
                    </dd>
                  </>
                )}

                {data.recordedDate && (
                  <>
                    <dt>Thời điểm ghi nhận</dt>
                    <dd>{formatDateTime(data.recordedDate)}</dd>
                  </>
                )}
              </dl>
            )}

            {data.resourceType === 'Observation' && (
              <dl className="shp-kv">
                <dt>Kết quả đo / Xét nghiệm</dt>
                <dd className="strong">{formatObservationReading(data, t)}</dd>

                {data.interpretation?.[0] && (
                  <>
                    <dt>Đánh giá ngưỡng</dt>
                    <dd>
                      {(() => {
                        const raw =
                          data.interpretation?.[0]?.coding?.[0]?.code ?? conceptText(data.interpretation?.[0]);
                        const mapped = raw ? INTERPRETATION_VI[raw.toUpperCase()] : undefined;
                        return mapped ? (
                          <span className={`shp-chip shp-chip--${mapped.tone}`}>
                            <span className="dot" />
                            {mapped.label}
                          </span>
                        ) : (
                          raw || '—'
                        );
                      })()}
                    </dd>
                  </>
                )}

                {(data.effectiveDateTime ?? data.effectivePeriod?.start ?? data.issued) && (
                  <>
                    <dt>Thời điểm đo</dt>
                    <dd>{formatDateTime(data.effectiveDateTime ?? data.effectivePeriod?.start ?? data.issued)}</dd>
                  </>
                )}

                {encounterId && (
                  <>
                    <dt>Phiếu khám gốc</dt>
                    <dd>
                      <Anchor component={Link} to={`/encounters/${encounterId}`} size="sm" onClick={onClose}>
                        Mở phiếu khám liên quan
                      </Anchor>
                    </dd>
                  </>
                )}
              </dl>
            )}
          </>
        )}

        <Divider />
        <Group justify="space-between" align="center">
          <Text size="xs" c="dimmed">
            Mã tham chiếu bản ghi gốc: {source.type}/{source.id}
          </Text>
          <Button variant="default" size="xs" onClick={onClose}>
            {t('common.close')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
