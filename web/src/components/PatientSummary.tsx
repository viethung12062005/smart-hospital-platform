import { Avatar, Badge, Button, Group, SimpleGrid, Text } from '@mantine/core';
import type { AllergyIntolerance, Condition, Observation, Patient } from '@medplum/fhirtypes';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ageFrom, conceptText, formatDate, formatDateTime, formatName } from '@/api/fhir';
import { Card } from './ui';

const INITIAL_SUMMARY_LIMIT = 6;

function initialsOf(name: string): string {
  const parts = name.trim().split(/\s+/).filter(Boolean);
  const first = parts[0];
  const last = parts[parts.length - 1];
  if (!first) return 'BN';
  if (parts.length === 1 || !last) return first.slice(0, 2).toUpperCase();
  return `${first.charAt(0)}${last.charAt(0)}`.toUpperCase();
}

function formatVitalValue(o: Observation): string {
  if (o.valueQuantity?.value !== undefined) {
    return `${o.valueQuantity.value} ${o.valueQuantity.unit ?? ''}`.trim();
  }
  if (o.component && o.component.length >= 2) {
    const sys = o.component.find((c) => c.code?.coding?.some((cd) => cd.code === '8480-6')) ?? o.component[0];
    const dia = o.component.find((c) => c.code?.coding?.some((cd) => cd.code === '8462-4')) ?? o.component[1];
    const sVal = sys?.valueQuantity?.value;
    const dVal = dia?.valueQuantity?.value;
    const unit = sys?.valueQuantity?.unit ?? dia?.valueQuantity?.unit ?? 'mmHg';
    if (sVal !== undefined && dVal !== undefined) {
      return `${sVal}/${dVal} ${unit}`;
    }
  }
  return o.valueString ?? '—';
}

/**
 * Patient record summary: follows the layout of the previous PoC portal's PatientSummary (allergy, diagnosis, vital-sign blocks),
 * rewritten for SHP's FHIR data. High-severity allergies are shown in red so doctors see them immediately.
 */
export function PatientBanner({ patient, actions }: { readonly patient: Patient; readonly actions?: ReactNode }) {
  const { t } = useTranslation();
  const age = ageFrom(patient.birthDate);
  const mrn = patient.identifier?.find((i) => i.system === 'urn:shp:mrn')?.value;
  const phone = patient.telecom?.find((c) => c.system === 'phone')?.value;
  const fullName = formatName(patient.name);
  return (
    <Card>
      <Group justify="space-between" align="center" wrap="wrap" gap="md">
        <Group gap="md" wrap="nowrap">
          <Avatar
            radius="xl"
            size="lg"
            styles={{ placeholder: { backgroundColor: 'var(--shp-teal-soft)', color: 'var(--shp-teal-d)' } }}
          >
            {initialsOf(fullName)}
          </Avatar>
          <div>
            <Text fw={700} size="lg">
              {fullName}
            </Text>
            <Text size="sm" c="dimmed">
              {t(`gender.${patient.gender ?? 'unknown'}`)} · {formatDate(patient.birthDate)}
              {age !== undefined && ` (${t('patient.age', { count: age })})`}
            </Text>
          </div>
        </Group>
        <Group gap="lg" align="center" wrap="wrap">
          <dl className="shp-kv" style={{ gridTemplateColumns: 'auto auto', gap: '6px 14px' }}>
            <dt>{t('patient.mrn')}</dt>
            <dd style={{ fontFamily: 'var(--shp-mono)', fontWeight: 600 }}>{mrn || '—'}</dd>
            <dt>{t('patient.phone')}</dt>
            <dd style={{ fontVariantNumeric: 'tabular-nums' }}>{phone || '—'}</dd>
          </dl>
          {actions}
        </Group>
      </Group>
    </Card>
  );
}

export function PatientSummary(props: {
  readonly conditions: Condition[];
  readonly allergies: AllergyIntolerance[];
  readonly vitals: Observation[];
}) {
  const { t } = useTranslation();
  const [showAllConditions, setShowAllConditions] = useState(false);
  const [showAllVitals, setShowAllVitals] = useState(false);

  const visibleConditions = showAllConditions ? props.conditions : props.conditions.slice(0, INITIAL_SUMMARY_LIMIT);
  const visibleVitals = showAllVitals ? props.vitals : props.vitals.slice(0, INITIAL_SUMMARY_LIMIT);

  const none = (
    <Text size="sm" c="dimmed">
      {t('patient.none')}
    </Text>
  );
  return (
    <SimpleGrid cols={{ base: 1, md: 3 }} spacing="md">
      <Card title={t('patient.allergies')} count={props.allergies.length}>
        {props.allergies.length === 0
          ? none
          : props.allergies.map((a) => (
              <Group key={a.id} justify="space-between" mb={8} wrap="nowrap">
                <Text size="sm" fw={500}>
                  {conceptText(a.code)}
                </Text>
                {a.criticality && (
                  <Badge color={a.criticality === 'high' ? 'red.9' : 'dark'} variant="light" size="sm">
                    {t(`clinical.crit.${a.criticality}`, { defaultValue: a.criticality })}
                  </Badge>
                )}
              </Group>
            ))}
      </Card>
      <Card title={t('patient.conditions')} count={props.conditions.length}>
        {props.conditions.length === 0 ? (
          none
        ) : (
          <>
            {visibleConditions.map((c) => (
              <div key={c.id} style={{ marginBottom: 10 }}>
                <Text size="sm" fw={600}>
                  {conceptText(c.code)}
                </Text>
                <Text size="xs" c="dimmed" mt={2}>
                  {c.code?.coding?.[0]?.code && (
                    <span className="shp-chip shp-chip--muted" style={{ height: 18, marginRight: 6 }}>
                      {c.code.coding[0].code}
                    </span>
                  )}
                  {formatDate(c.onsetDateTime)}
                </Text>
              </div>
            ))}
            {props.conditions.length > INITIAL_SUMMARY_LIMIT && (
              <Button variant="subtle" size="compact-xs" px={0} onClick={() => setShowAllConditions((prev) => !prev)}>
                {showAllConditions ? 'Thu gọn' : `Xem tất cả (${props.conditions.length})`}
              </Button>
            )}
          </>
        )}
      </Card>
      <Card title={t('patient.vitals')} count={props.vitals.length}>
        {props.vitals.length === 0 ? (
          none
        ) : (
          <>
            <dl className="shp-kv" style={{ gridTemplateColumns: 'minmax(0,1fr) auto', gap: '8px 12px' }}>
              {visibleVitals.map((o) => (
                <div key={o.id} style={{ display: 'contents' }}>
                  <dt title={formatDateTime(o.effectiveDateTime)} style={{ color: 'var(--shp-ink)', fontSize: 13 }}>
                    {conceptText(o.code)}
                  </dt>
                  <dd style={{ fontVariantNumeric: 'tabular-nums', fontWeight: 600, textAlign: 'right' }}>
                    {formatVitalValue(o)}
                  </dd>
                </div>
              ))}
            </dl>
            {props.vitals.length > INITIAL_SUMMARY_LIMIT && (
              <Button
                variant="subtle"
                size="compact-xs"
                px={0}
                mt="xs"
                onClick={() => setShowAllVitals((prev) => !prev)}
              >
                {showAllVitals ? 'Thu gọn' : `Xem tất cả (${props.vitals.length})`}
              </Button>
            )}
          </>
        )}
      </Card>
    </SimpleGrid>
  );
}
