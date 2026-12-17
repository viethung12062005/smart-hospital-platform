import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { getMe } from '@/api/clinical';
import { listDocuments } from '@/api/documents';
import { refId } from '@/api/fhir';
import { DocumentList } from '@/components/DocumentList';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';

/** The patient's own released documents (WEB-25; US-039, AC-05.3): the server returns nothing else. */
export function MyDocumentsPage() {
  const { t } = useTranslation();
  const me = useQuery({ queryKey: ['me'], queryFn: getMe });
  const patientId = refId(me.data?.fhirUser);
  const documents = useQuery({
    queryKey: ['documents', patientId],
    queryFn: () => listDocuments(patientId!),
    enabled: !!patientId,
  });
  return (
    <div className="shp-page">
      <PageHeader title={t('documents.mine')} sub={t('documents.mineSub')} />
      <ProblemAlert error={me.error ?? documents.error} />
      <Card>
        {(me.isLoading || documents.isLoading) && <Loading />}
        {((me.data && !patientId) || documents.data?.items.length === 0) && (
          <EmptyState title={t('documents.mineEmpty')} />
        )}
        <DocumentList items={documents.data?.items ?? []} truncated={documents.data?.truncated} />
      </Card>
    </div>
  );
}
