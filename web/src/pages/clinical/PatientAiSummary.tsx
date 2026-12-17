import { Alert, Anchor, Button, Group, Modal, Stack, Text } from '@mantine/core';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';

import { summarizePatient, SUMMARY_SECTIONS } from '@/api/ai';

import { isClientError, newIdempotencyKey } from '@/api/client';

import { parseSummarySource, readSummarySource, type SummarySource } from '@/api/summarySources';

import { conceptText, formatDateTime } from '@/api/fhir';

import { Card, EmptyState, Loading, ProblemAlert } from '@/components/ui';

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

  const result = summary.data;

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
        <ProblemAlert error={summary.error} />

        {!result && !summary.isPending && !summary.isError && (
          <Text size="sm" c="dimmed">
            {t('aiSummary.hint')}
          </Text>
        )}

        {summary.isPending && <Loading />}

        {result && !summary.isPending && !summary.isError && (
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
                        <Text size="sm">{item.text}</Text>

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
                              <Anchor key={ref} component={Link} to={`/encounters/${source.id}`} size="xs">
                                {ref}
                              </Anchor>
                            ) : (
                              <Anchor
                                key={ref}
                                component="button"
                                type="button"
                                size="xs"
                                onClick={() => setSelected(source)}
                              >
                                {ref}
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
