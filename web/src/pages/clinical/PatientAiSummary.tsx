import { Alert, Anchor, Button, Group, Modal, Stack, Text } from '@mantine/core';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';

import { summarizePatient, SUMMARY_SECTIONS, type PatientAiSummaryResult, type PatientSummaryItem } from '@/api/ai';

import { getPatientSummary, searchEncounters } from '@/api/clinical';

import { isClientError, newIdempotencyKey } from '@/api/client';

import { parseSummarySource, readSummarySource, type SummarySource } from '@/api/summarySources';

import { conceptText, formatDateTime } from '@/api/fhir';

import { Card, EmptyState, Loading, ProblemAlert } from '@/components/ui';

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
  const problem = outage ? structured.error : summary.error;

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

function SourceDialog({
  patientId,
  source,
  onClose,
}: {
  readonly patientId: string;
  readonly source: SummarySource;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();

  const record = useQuery({
    queryKey: ['ai-summary-source', patientId, source.type, source.id],

    queryFn: ({ signal }) => readSummarySource(patientId, source, signal),

    retry: false,
    staleTime: 0,
    gcTime: 0,
  });

  const data = record.data;

  return (
    <Modal opened onClose={onClose} title={t('aiSummary.sourceTitle')}>
      <Stack gap="sm">
        <Text size="xs" c="dimmed">
          {source.type}/{source.id}
        </Text>

        {record.isLoading && <Loading />}

        <ProblemAlert error={record.error} />

        {data && !record.error && (
          <>
            <Text fw={600}>{conceptText(data.code)}</Text>

            {data.resourceType === 'Condition' && <Text size="sm">{conceptText(data.clinicalStatus)}</Text>}

            {data.resourceType === 'AllergyIntolerance' && <Text size="sm">{data.criticality}</Text>}

            {data.resourceType === 'Observation' && (
              <>
                <Text size="sm">
                  {data.valueQuantity?.value} {data.valueQuantity?.unit}
                  {data.valueString}
                  {conceptText(data.valueCodeableConcept)}
                </Text>

                {data.component?.map((component, index) => (
                  <Text key={index} size="sm">
                    {conceptText(component.code)}: {component.valueQuantity?.value} {component.valueQuantity?.unit}
                    {component.valueString}
                    {conceptText(component.valueCodeableConcept)}
                  </Text>
                ))}

                <Text size="xs" c="dimmed">
                  {formatDateTime(data.effectiveDateTime ?? data.effectivePeriod?.start ?? data.issued)}
                </Text>
              </>
            )}
          </>
        )}
      </Stack>
    </Modal>
  );
}
