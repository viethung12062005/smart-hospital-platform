import {
  Alert,
  Button,
  FileInput,
  Group,
  Modal,
  Progress,
  Select,
  Stack,
  Text,
  Textarea,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import type { DocumentReference } from '@medplum/fhirtypes';
import { IconFileUpload } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  DOCUMENT_MIME_TYPES,
  documentState,
  fileProblem,
  isReleased,
  listDocuments,
  releaseDocument,
  StorageError,
} from '@/api/documents';
import { DOCUMENT_TYPES } from '@/api/terminology';
import { useAuth } from '@/auth/useAuth';
import { useBreakGlass } from './breakGlassSessions';
import { DocumentList } from '@/components/DocumentList';
import { Card, EmptyState, Loading, ProblemAlert } from '@/components/ui';
import { useDocumentUpload } from './useDocumentUpload';

const POLL_MS = 5_000;
/** Every check is an audited read of the patient's documents, so it must not go on for as long as the page is open. */
const POLL_FOR_MS = 120_000;
const NOTE_MAX = 500;
const TITLE_MAX = 200;

/**
 * The documents of a patient for doctors and nurses (WEB-25; US-035, US-037, US-038): upload straight to storage,
 * follow the malware scan, open through a 5-minute link, and release to the patient (doctors only).
 */
export function PatientDocuments({ patientId }: { readonly patientId: string }) {
  const { t } = useTranslation();
  const { user } = useAuth();
  const { remainingMs, checking } = useBreakGlass(patientId);
  const readOnlyBreakGlass = checking || remainingMs !== undefined;
  const queryClient = useQueryClient();
  const [uploadOpen, setUploadOpen] = useState(false);
  const [releasing, setReleasing] = useState<DocumentReference>();
  // released from this page: shown at once, also when the list does not carry the release
  const [released, setReleased] = useState<ReadonlySet<string>>(new Set());
  const [pollUntil, setPollUntil] = useState(() => Date.now() + POLL_FOR_MS);

  const documents = useQuery({
    queryKey: ['documents', patientId],
    queryFn: () => listDocuments(patientId),
    refetchInterval: (query) =>
      Date.now() < pollUntil && query.state.data?.items.some((d) => documentState(d) === 'scanning') ? POLL_MS : false,
  });
  const items = documents.data?.items ?? [];
  const scanning = items.some((d) => documentState(d) === 'scanning');

  function checkAgain(): void {
    setPollUntil(Date.now() + POLL_FOR_MS);
    void queryClient.invalidateQueries({ queryKey: ['documents', patientId] });
  }

  return (
    <Card
      title={t('documents.title')}
      actions={
        !readOnlyBreakGlass ? (
          <Button size="xs" leftSection={<IconFileUpload size={15} />} onClick={() => setUploadOpen(true)}>
            {t('documents.upload')}
          </Button>
        ) : undefined
      }
    >
      <ProblemAlert error={documents.error} />
      {documents.isLoading && <Loading />}
      {documents.data && items.length === 0 && <EmptyState title={t('documents.empty')} />}
      {scanning && (
        <Group justify="space-between" gap="sm" mb="sm">
          <Text size="sm" role="status">
            {t('documents.scanningHint')}
          </Text>
          <Button size="xs" variant="default" loading={documents.isFetching} onClick={checkAgain}>
            {t('documents.checkAgain')}
          </Button>
        </Group>
      )}
      <DocumentList
        items={items}
        truncated={documents.data?.truncated}
        released={(d) => isReleased(d) || released.has(d.id ?? '')}
        onRelease={user?.roles.includes('doctor') && !readOnlyBreakGlass ? setReleasing : undefined}
      />
      <UploadModal
        patientId={patientId}
        opened={uploadOpen}
        onClose={() => setUploadOpen(false)}
        onDone={() => {
          setUploadOpen(false);
          notifications.show({ color: 'teal', message: t('documents.uploaded') });
          void queryClient.invalidateQueries({ queryKey: ['timeline', patientId] });
          checkAgain();
        }}
      />
      {releasing && (
        <ReleaseModal
          document={releasing}
          onClose={() => setReleasing(undefined)}
          onDone={(id) => {
            setReleasing(undefined);
            setReleased((ids) => new Set(ids).add(id));
            notifications.show({ color: 'teal', message: t('documents.releasedDone') });
          }}
        />
      )}
    </Card>
  );
}

function UploadModal(props: {
  readonly patientId: string;
  readonly opened: boolean;
  readonly onClose: () => void;
  readonly onDone: () => void;
}) {
  const { t } = useTranslation();
  const [type, setType] = useState<string | null>(null);
  const [title, setTitle] = useState('');
  const [file, setFile] = useState<File | null>(null);

  function reset(): void {
    setType(null);
    setTitle('');
    setFile(null);
  }

  const { phase, percent, error, busy, upload, cancel } = useDocumentUpload(() => {
    reset();
    props.onDone();
  });
  const problem = file ? fileProblem(file) : undefined;
  const ready = !!type && title.trim() !== '' && !!file && !problem;

  function close(): void {
    cancel();
    reset();
    props.onClose();
  }

  return (
    <Modal
      opened={props.opened}
      onClose={close}
      title={t('documents.uploadTitle')}
      closeOnClickOutside={!busy}
      closeButtonProps={{ 'aria-label': t('common.close') }}
    >
      <form
        onSubmit={(e) => {
          e.preventDefault();
          if (ready && !busy) upload({ patientId: props.patientId, type, title: title.trim(), file });
        }}
      >
        <Stack gap="sm">
          <Select
            label={t('documents.type')}
            required
            disabled={busy}
            data={DOCUMENT_TYPES.map((c) => ({
              value: c.code,
              label: t(`documents.types.${c.code}`, { defaultValue: c.display }),
            }))}
            value={type}
            onChange={setType}
          />
          <TextInput
            label={t('documents.name')}
            required
            disabled={busy}
            maxLength={TITLE_MAX}
            value={title}
            onChange={(e) => setTitle(e.currentTarget.value)}
          />
          <FileInput
            label={t('documents.file')}
            description={t('documents.fileHint')}
            required
            disabled={busy}
            clearable
            clearButtonProps={{ 'aria-label': t('documents.removeFile') }}
            accept={DOCUMENT_MIME_TYPES.join(',')}
            leftSection={<IconFileUpload size={16} />}
            value={file}
            onChange={setFile}
            error={problem && t(`documents.fileProblem.${problem}`)}
          />
          {busy && (
            <div>
              <Text size="sm" mb={4} role="status">
                {t(`documents.phase.${phase}`, { percent })}
              </Text>
              <Progress.Root size="lg">
                <Progress.Section
                  value={phase === 'uploading' ? percent : 100}
                  animated={phase !== 'uploading'}
                  aria-label={t('documents.progress')}
                />
              </Progress.Root>
            </div>
          )}
          {error instanceof StorageError ? (
            <Alert color="red" title={t('error.title')}>
              {t('documents.storageError')}
            </Alert>
          ) : (
            <ProblemAlert error={error} messages={{ 'upload-incomplete': t('documents.uploadIncomplete') }} />
          )}
          <Group justify="flex-end">
            <Button variant="default" onClick={close}>
              {t('common.cancel')}
            </Button>
            <Button type="submit" disabled={!ready} loading={busy}>
              {t(error ? 'common.retry' : 'documents.upload')}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}

function ReleaseModal(props: {
  readonly document: DocumentReference;
  readonly onClose: () => void;
  readonly onDone: (id: string) => void;
}) {
  const { t } = useTranslation();
  const [note, setNote] = useState('');
  const id = props.document.id ?? '';
  const release = useMutation({
    mutationFn: () => releaseDocument(id, note.trim() || undefined),
    onSuccess: () => props.onDone(id),
  });
  return (
    <Modal
      opened
      onClose={props.onClose}
      title={t('documents.releaseTitle')}
      closeButtonProps={{ 'aria-label': t('common.close') }}
    >
      <Stack gap="sm">
        <Text size="sm" fw={600}>
          {props.document.description}
        </Text>
        <Text size="sm">{t('documents.releaseWarning')}</Text>
        <Textarea
          label={t('documents.releaseNote')}
          maxLength={NOTE_MAX}
          autosize
          minRows={2}
          value={note}
          onChange={(e) => setNote(e.currentTarget.value)}
        />
        <ProblemAlert error={release.error} messages={{ 'invalid-state-transition': t('documents.releaseConflict') }} />
        <Group justify="flex-end">
          <Button variant="default" onClick={props.onClose}>
            {t('common.cancel')}
          </Button>
          <Button loading={release.isPending} onClick={() => release.mutate()}>
            {t('documents.release')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
