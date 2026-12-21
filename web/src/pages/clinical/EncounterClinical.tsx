import {
  Alert,
  Badge,
  Button,
  Group,
  SegmentedControl,
  Select,
  Stack,
  Text,
  Textarea,
  TextInput,
  Tooltip,
  type ComboboxItem,
  type OptionsFilter,
} from '@mantine/core';
import type { AllergyIntolerance, Condition, Encounter } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError } from '@/api/client';
import {
  addAddendum,
  addenda,
  ALLERGY_CLINICAL,
  CONDITION_CATEGORY,
  CONDITION_CLINICAL,
  CONDITION_VERIFICATION,
  createAllergy,
  createCondition,
  finishEncounter,
  ICD10_SYSTEM,
  isVisitDiagnosis,
  markConditionEnteredInError,
  searchAllergies,
  searchConditions,
} from '@/api/clinical';
import { formatDateTime } from '@/api/fhir';
import { conditionCodeDisplay, ICD10, icd10Display, icd10SearchText, stripVietnameseAccents } from '@/api/terminology';
import { EmptyState, ProblemAlert } from '@/components/ui';

const ADDENDUM_MAX = 4000;

const ICD10_SEARCH_INDEX = new Map<string, string>(ICD10.map((c) => [c.code, icd10SearchText(c.code)]));

const icd10OptionsFilter: OptionsFilter = ({ options, search }) => {
  const query = stripVietnameseAccents(search.trim().toLowerCase());
  if (!query) return options.slice(0, 40);
  const terms = query.split(/\s+/).filter(Boolean);
  const matched: ComboboxItem[] = [];
  for (const item of options) {
    if (!('value' in item)) continue;
    const hay = ICD10_SEARCH_INDEX.get(item.value) ?? item.label.toLowerCase();
    if (terms.every((term) => hay.includes(term))) {
      matched.push(item);
      if (matched.length >= 40) break;
    }
  }
  return matched;
};

/** The visit's Conditions, shared by the diagnosis card and the finish button (one query). */
function useVisitConditions(patientId: string) {
  return useQuery({ queryKey: ['conditions', patientId], queryFn: () => searchConditions(patientId) });
}

/**
 * C14: end the visit. Disabled until the visit has an encounter-diagnosis that is not entered-in-error (Done when:
 * block finish when diagnosis missing); the server checks the same rule (422 diagnosis-required).
 */
export function FinishButton(props: { readonly encounterId: string; readonly patientId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const conditions = useVisitConditions(props.patientId);
  const hasDiagnosis = (conditions.data ?? []).some((c) => isVisitDiagnosis(c, props.encounterId));
  const finish = useMutation({
    mutationFn: () => finishEncounter(props.encounterId),
    onSuccess: async () => {
      notifications.show({ color: 'teal', message: t('clinical.finished') });
      await queryClient.invalidateQueries({ queryKey: ['encounter', props.encounterId] });
      void queryClient.invalidateQueries({ queryKey: ['encounters'] });
      void queryClient.invalidateQueries({ queryKey: ['queue'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['patient-summary', props.patientId] });
      void queryClient.invalidateQueries({ queryKey: ['timeline', props.patientId] });
    },
  });
  return (
    <Stack gap={4} align="flex-end">
      <Tooltip label={t('clinical.finishNeedsDiagnosis')} disabled={hasDiagnosis}>
        <span>
          <Button disabled={!hasDiagnosis} loading={finish.isPending} onClick={() => finish.mutate()}>
            {t('clinical.finish')}
          </Button>
        </span>
      </Tooltip>
      {!hasDiagnosis && !conditions.isLoading && (
        <Text size="xs" c="dimmed">
          {t('clinical.finishNeedsDiagnosis')}
        </Text>
      )}
      <ProblemAlert error={finish.error} />
    </Stack>
  );
}

/** C17: diagnoses of this visit (ICD-10) and underlying conditions; a wrong one is marked entered-in-error. */
export function DiagnosisCard(props: {
  readonly encounterId: string;
  readonly patientId: string;
  readonly editable: boolean;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const conditions = useVisitConditions(props.patientId);
  const [code, setCode] = useState<string | null>(null);
  const [category, setCategory] = useState('encounter-diagnosis');
  const [verification, setVerification] = useState('confirmed');
  const [note, setNote] = useState('');
  const refresh = async () => {
    await queryClient.invalidateQueries({ queryKey: ['conditions', props.patientId] });
    void queryClient.invalidateQueries({ queryKey: ['patient-summary', props.patientId] });
    void queryClient.invalidateQueries({ queryKey: ['timeline', props.patientId] });
  };

  const icd10Options = useMemo(
    () =>
      ICD10.map((c) => ({
        value: c.code,
        label: `${c.code} · ${icd10Display(c.code, i18n.language) ?? c.display}`,
      })),
    [i18n.language],
  );

  const add = useMutation({
    mutationFn: () => {
      const display = icd10Display(code ?? undefined, 'vi') ?? ICD10.find((c) => c.code === code)?.display;
      const c: Condition = {
        resourceType: 'Condition',
        clinicalStatus: { coding: [{ system: CONDITION_CLINICAL, code: 'active' }] },
        verificationStatus: { coding: [{ system: CONDITION_VERIFICATION, code: verification }] },
        category: [{ coding: [{ system: CONDITION_CATEGORY, code: category }] }],
        code: {
          coding: [{ system: ICD10_SYSTEM, code: code ?? '', display }],
          ...(display ? { text: display } : {}),
        },
        subject: { reference: `Patient/${props.patientId}` },
        encounter: category === 'encounter-diagnosis' ? { reference: `Encounter/${props.encounterId}` } : undefined,
        note: note.trim() ? [{ text: note.trim() }] : undefined,
      };
      return createCondition(c);
    },
    onSuccess: async () => {
      setCode(null);
      setNote('');
      await refresh();
    },
  });
  const retract = useMutation({
    mutationFn: markConditionEnteredInError,
    onSuccess: refresh,
    onError: (err) => {
      if (err instanceof ApiError && err.status === 412) {
        void queryClient.invalidateQueries({ queryKey: ['conditions', props.patientId] });
      }
    },
  });

  // this visit's diagnoses first, then the patient's underlying conditions
  const shown = (conditions.data ?? [])
    .filter(
      (c) =>
        c.encounter?.reference === `Encounter/${props.encounterId}` ||
        c.category?.[0]?.coding?.[0]?.code === 'problem-list-item',
    )
    .sort((a, b) => {
      const aVisit = a.encounter?.reference === `Encounter/${props.encounterId}` ? 0 : 1;
      const bVisit = b.encounter?.reference === `Encounter/${props.encounterId}` ? 0 : 1;
      return aVisit - bVisit;
    });

  return (
    <Stack gap="sm">
      {props.editable && (
        <>
          <SegmentedControl
            value={category}
            onChange={setCategory}
            data={[
              { value: 'encounter-diagnosis', label: t('clinical.visitDiagnosis') },
              { value: 'problem-list-item', label: t('clinical.underlying') },
            ]}
          />
          <Select
            label={t('clinical.icd10')}
            placeholder={t('clinical.icd10Pick')}
            data={icd10Options}
            filter={icd10OptionsFilter}
            value={code}
            onChange={setCode}
            searchable
            nothingFoundMessage={t('common.noData')}
          />
          <Select
            label={t('clinical.verification')}
            data={[
              { value: 'confirmed', label: t('clinical.confirmed') },
              { value: 'provisional', label: t('clinical.provisional') },
            ]}
            value={verification}
            onChange={(v) => setVerification(v ?? 'confirmed')}
            allowDeselect={false}
          />
          <TextInput
            label={t('clinical.conditionNote')}
            value={note}
            onChange={(e) => setNote(e.currentTarget.value)}
            maxLength={2000}
          />
          <ProblemAlert error={add.error ?? retract.error} />
          <Group justify="flex-end">
            <Button disabled={!code} loading={add.isPending} onClick={() => add.mutate()}>
              {t('clinical.addDiagnosis')}
            </Button>
          </Group>
        </>
      )}
      <ProblemAlert error={conditions.error} />
      {shown.length === 0 ? (
        <EmptyState compact title={t('clinical.noDiagnosis')} />
      ) : (
        <ul className="shp-list" aria-label={t('clinical.diagnoses')}>
          {shown.map((c) => {
            const verCode = c.verificationStatus?.coding?.[0]?.code;
            const wrong = verCode === 'entered-in-error';
            const ofVisit = c.encounter?.reference === `Encounter/${props.encounterId}`;
            const isUnderlying = c.category?.[0]?.coding?.[0]?.code === 'problem-list-item';
            const icdCode = c.code?.coding?.[0]?.code;
            const displayText = conditionCodeDisplay(c.code, i18n.language);
            return (
              <li key={c.id}>
                <Group justify="space-between" wrap="nowrap" align="flex-start" gap="xs">
                  <div>
                    <Text td={wrong ? 'line-through' : undefined} fw={600}>
                      {icdCode ? `${icdCode} · ${displayText}` : displayText}
                    </Text>
                    <Group gap={6} mt={2}>
                      <Badge color={ofVisit ? undefined : 'blue'} variant="light" size="sm">
                        {ofVisit ? t('clinical.visitDiagnosis') : t('clinical.underlying')}
                      </Badge>
                      {verCode === 'provisional' && (
                        <Badge color="orange" variant="outline" size="sm">
                          {t('clinical.provisional')}
                        </Badge>
                      )}
                      {wrong && (
                        <Badge color="gray" size="sm">
                          {t('clinical.enteredInError')}
                        </Badge>
                      )}
                    </Group>
                    {c.note?.[0]?.text && (
                      <Text size="xs" c="dimmed" mt={2}>
                        {c.note
                          .map((n) => n.text)
                          .filter(Boolean)
                          .join(' · ')}
                      </Text>
                    )}
                  </div>
                  {props.editable && (ofVisit || isUnderlying) && !wrong && (
                    <Button
                      variant="subtle"
                      color="red"
                      size="xs"
                      loading={retract.isPending && retract.variables?.id === c.id}
                      onClick={() => retract.mutate(c)}
                    >
                      {ofVisit ? t('clinical.markWrong') : 'Ghi nhầm bệnh nền'}
                    </Button>
                  )}
                </Group>
              </li>
            );
          })}
        </ul>
      )}
    </Stack>
  );
}

/** C18: the patient's allergies; a doctor or a nurse adds one during an active encounter. */
export function AllergyCard(props: {
  readonly patientId: string;
  readonly editable: boolean;
  readonly lockedHint?: string;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const allergies = useQuery({
    queryKey: ['allergies', props.patientId],
    queryFn: () => searchAllergies(props.patientId),
  });
  const [substance, setSubstance] = useState('');
  const [criticality, setCriticality] = useState<string | null>(null);
  const [reaction, setReaction] = useState('');
  const add = useMutation({
    mutationFn: () => {
      const a: AllergyIntolerance = {
        resourceType: 'AllergyIntolerance',
        clinicalStatus: { coding: [{ system: ALLERGY_CLINICAL, code: 'active' }] },
        code: { text: substance.trim() },
        patient: { reference: `Patient/${props.patientId}` },
        criticality: (criticality as AllergyIntolerance['criticality']) ?? undefined,
        reaction: reaction.trim() ? [{ manifestation: [{ text: reaction.trim() }] }] : undefined,
      };
      return createAllergy(a);
    },
    onSuccess: async () => {
      setSubstance('');
      setCriticality(null);
      setReaction('');
      await queryClient.invalidateQueries({ queryKey: ['allergies', props.patientId] });
      void queryClient.invalidateQueries({ queryKey: ['patient-summary', props.patientId] });
      void queryClient.invalidateQueries({ queryKey: ['timeline', props.patientId] });
    },
  });

  const list = allergies.data ?? [];
  return (
    <Stack gap="sm">
      {!props.editable && props.lockedHint && (
        <Alert color="gray" variant="light">
          <Text size="xs">{props.lockedHint}</Text>
        </Alert>
      )}
      {props.editable && (
        <>
          <TextInput
            label={t('clinical.allergen')}
            value={substance}
            onChange={(e) => setSubstance(e.currentTarget.value)}
            maxLength={200}
          />
          <Group grow align="flex-start">
            <Select
              label={t('clinical.criticality')}
              data={[
                { value: 'low', label: t('clinical.critLow') },
                { value: 'high', label: t('clinical.critHigh') },
                { value: 'unable-to-assess', label: t('clinical.critUnknown') },
              ]}
              value={criticality}
              onChange={setCriticality}
              clearable
            />
            <TextInput
              label={t('clinical.reaction')}
              value={reaction}
              onChange={(e) => setReaction(e.currentTarget.value)}
              maxLength={200}
            />
          </Group>
          <ProblemAlert error={add.error} />
          <Group justify="flex-end">
            <Button disabled={!substance.trim()} loading={add.isPending} onClick={() => add.mutate()}>
              {t('clinical.addAllergy')}
            </Button>
          </Group>
        </>
      )}
      <ProblemAlert error={allergies.error} />
      {list.length === 0 ? (
        <EmptyState compact title={t('clinical.noAllergy')} />
      ) : (
        <ul className="shp-list" aria-label={t('patient.allergies')}>
          {list.map((a) => (
            <li key={a.id}>
              <Text fw={600}>{a.code?.text}</Text>
              <Text size="sm" c="dimmed">
                {[
                  a.criticality ? t(`clinical.crit.${a.criticality}`) : undefined,
                  a.reaction?.[0]?.manifestation?.[0]?.text,
                ]
                  .filter(Boolean)
                  .join(' · ')}
              </Text>
            </li>
          ))}
        </ul>
      )}
    </Stack>
  );
}

/** C15: after the visit ends the doctor adds an addendum; the original content stays as it was. */
export function AddendumCard(props: {
  readonly encounter: Encounter;
  readonly etag: string | undefined;
  readonly editable: boolean;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [text, setText] = useState('');
  const id = props.encounter.id ?? '';
  const add = useMutation({
    mutationFn: () => addAddendum(id, props.etag, text.trim()),
    onSuccess: async () => {
      setText('');
      notifications.show({ color: 'teal', message: t('clinical.addendumSaved') });
      await queryClient.invalidateQueries({ queryKey: ['encounter', id] });
      const pid = props.encounter.subject?.reference?.replace(/^Patient\//, '');
      if (pid) {
        void queryClient.invalidateQueries({ queryKey: ['timeline', pid] });
      }
    },
    onError: (err) => {
      if (err instanceof ApiError && err.status === 412) {
        void queryClient.invalidateQueries({ queryKey: ['encounter', id] });
      }
    },
  });
  const list = addenda(props.encounter);
  return (
    <Stack gap="sm">
      {list.length === 0 ? (
        <EmptyState compact title={t('clinical.noAddendum')} />
      ) : (
        <ul className="shp-list" aria-label={t('clinical.addenda')}>
          {list.map((a, i) => (
            <li key={`${a.recordedAt ?? ''}-${i}`}>
              <Text size="sm" c="dimmed">
                {formatDateTime(a.recordedAt)}
              </Text>
              <Text style={{ whiteSpace: 'pre-wrap' }}>{a.text}</Text>
            </li>
          ))}
        </ul>
      )}
      {props.editable && (
        <>
          <Textarea
            label={t('clinical.addendum')}
            value={text}
            onChange={(e) => setText(e.currentTarget.value)}
            autosize
            minRows={3}
            maxLength={ADDENDUM_MAX}
          />
          <ProblemAlert error={add.error} />
          <Group justify="flex-end">
            <Button disabled={!text.trim()} loading={add.isPending} onClick={() => add.mutate()}>
              {t('clinical.addAddendum')}
            </Button>
          </Group>
        </>
      )}
    </Stack>
  );
}
