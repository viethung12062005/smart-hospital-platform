import { Alert, Badge, Button, Group, Stack, Table, Text } from '@mantine/core';
import { useInfiniteQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { listMyAccessLog, type PatientAccessLogItem } from '@/api/audit';
import { formatDateTime } from '@/api/fhir';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';

const PAGE_SIZE = 20;

export function MyAccessLogPage() {
  const { t } = useTranslation();

  const logQuery = useInfiniteQuery({
    queryKey: ['my-access-log'],
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam, signal }) => listMyAccessLog({ limit: PAGE_SIZE, cursor: pageParam }, signal),
    getNextPageParam: (lastPage) => lastPage.nextCursor ?? undefined,
  });

  if (logQuery.isLoading) return <Loading />;

  const items: PatientAccessLogItem[] = logQuery.data?.pages.flatMap((page) => [...page.items]) ?? [];

  function actionLabel(action: string): string {
    return t(`myAccessLog.actions.${action}`, { defaultValue: action });
  }

  function purposeLabel(purpose: string): string {
    return t(`myAccessLog.purposes.${purpose}`, { defaultValue: purpose });
  }

  function roleLabel(role: string): string {
    return t(`role.${role}`, { defaultValue: role });
  }

  return (
    <div className="shp-page">
      <PageHeader title={t('myAccessLog.title')} sub={t('myAccessLog.sub')} />

      <Stack gap="md">
        <Alert color="blue" variant="light">
          <Text size="sm">{t('myAccessLog.retentionNote')}</Text>
        </Alert>

        {logQuery.isError && <ProblemAlert error={logQuery.error} />}

        {(items.length > 0 || !logQuery.isError) && (
          <Card>
            {items.length === 0 ? (
              <EmptyState title={t('myAccessLog.empty')} />
            ) : (
              <Stack gap="md">
                <Table.ScrollContainer minWidth={680}>
                  <Table striped highlightOnHover withTableBorder aria-label={t('myAccessLog.tableLabel')}>
                    <Table.Thead>
                      <Table.Tr>
                        <Table.Th>{t('myAccessLog.colTime')}</Table.Th>
                        <Table.Th>{t('myAccessLog.colStaff')}</Table.Th>
                        <Table.Th>{t('myAccessLog.colRole')}</Table.Th>
                        <Table.Th>{t('myAccessLog.colDepartment')}</Table.Th>
                        <Table.Th>{t('myAccessLog.colAction')}</Table.Th>
                        <Table.Th>{t('myAccessLog.colPurpose')}</Table.Th>
                        <Table.Th>{t('myAccessLog.colStatus')}</Table.Th>
                      </Table.Tr>
                    </Table.Thead>
                    <Table.Tbody>
                      {items.map((item, idx) => (
                        <Table.Tr
                          key={`${item.occurredAt}-${item.action}-${idx}`}
                          data-emergency={item.emergencyAccess ? 'true' : 'false'}
                        >
                          <Table.Td>{formatDateTime(item.occurredAt)}</Table.Td>
                          <Table.Td>{item.actorName ?? t('myAccessLog.unknownStaff')}</Table.Td>
                          <Table.Td>{roleLabel(item.actorRole)}</Table.Td>
                          <Table.Td>{item.department ?? t('myAccessLog.unknownDepartment')}</Table.Td>
                          <Table.Td>{actionLabel(item.action)}</Table.Td>
                          <Table.Td>
                            <Badge color={item.emergencyAccess ? 'red' : 'blue'} variant="light">
                              {purposeLabel(item.purposeOfUse)}
                            </Badge>
                          </Table.Td>
                          <Table.Td>
                            {item.emergencyAccess ? (
                              <Group gap="xs">
                                <Badge color="red" variant="filled">
                                  {t('myAccessLog.emergencyBadge')}
                                </Badge>
                                <Badge color={item.dpoReviewStatus === 'reviewed' ? 'teal' : 'orange'} variant="light">
                                  {item.dpoReviewStatus === 'reviewed'
                                    ? t('myAccessLog.dpoReviewed')
                                    : t('myAccessLog.dpoPending')}
                                </Badge>
                              </Group>
                            ) : (
                              <Text size="sm" c="dimmed">
                                —
                              </Text>
                            )}
                          </Table.Td>
                        </Table.Tr>
                      ))}
                    </Table.Tbody>
                  </Table>
                </Table.ScrollContainer>

                {logQuery.hasNextPage && (
                  <Group justify="center">
                    <Button
                      variant="light"
                      loading={logQuery.isFetchingNextPage}
                      onClick={() => logQuery.fetchNextPage()}
                    >
                      {logQuery.isFetchingNextPage ? t('myAccessLog.loadingMore') : t('myAccessLog.loadMore')}
                    </Button>
                  </Group>
                )}
              </Stack>
            )}
          </Card>
        )}
      </Stack>
    </div>
  );
}
