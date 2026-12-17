import { Tabs } from '@mantine/core';
import { IconFileSpreadsheet, IconListDetails, IconShieldCheck } from '@tabler/icons-react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '@/auth/useAuth';
import { PageHeader } from '@/components/ui';
import { AuditQueryPanel } from './AuditQueryPanel';
import { AuditExportPanel } from './AuditExportPanel';
import { BreakGlassReviewPanel } from './BreakGlassReviewPanel';
import { auditPermissions } from './auditValidation';

/** WEB-26: audit search, CSV exports and emergency access review. */
export function AuditPage() {
  const { t } = useTranslation();
  const { user } = useAuth();

  const permissions = auditPermissions(user?.roles ?? []);

  if (!user || !permissions.canAccess) return null;

  const sessionKey = `${user.sub}:${[...user.roles].sort().join(',')}`;

  return (
    <div className="shp-page">
      <PageHeader title={t('audit.title')} sub={t('audit.sub')} />

      <Tabs key={sessionKey} defaultValue="events" keepMounted>
        <Tabs.List mb="md">
          <Tabs.Tab value="events" leftSection={<IconListDetails size={16} />}>
            {t('audit.eventsTab')}
          </Tabs.Tab>

          <Tabs.Tab value="exports" leftSection={<IconFileSpreadsheet size={16} />}>
            {t('audit.exportsTab')}
          </Tabs.Tab>

          <Tabs.Tab value="reviews" leftSection={<IconShieldCheck size={16} />}>
            {t('audit.reviewsTab')}
          </Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="events">
          <AuditQueryPanel />
        </Tabs.Panel>

        <Tabs.Panel value="exports">
          <AuditExportPanel />
        </Tabs.Panel>

        <Tabs.Panel value="reviews">
          <BreakGlassReviewPanel />
        </Tabs.Panel>
      </Tabs>
    </div>
  );
}
