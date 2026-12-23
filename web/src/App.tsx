import { MantineProvider } from '@mantine/core';
import { DatesProvider } from '@mantine/dates';
import { Notifications } from '@mantine/notifications';
import { QueryClientProvider, type QueryClient } from '@tanstack/react-query';
import { lazy, Suspense, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { BrowserRouter, Navigate, Route, Routes, useLocation, type RouterProps } from 'react-router-dom';
import { AuthProvider } from '@/auth/AuthProvider';
import { useAuth } from '@/auth/useAuth';
import { RequireRole } from '@/auth/RequireRole';
import type { Role } from '@/auth/roles';
import { EmptyState, Loading } from '@/components/ui';
import { AppShell } from '@/layout/AppShell';
import { AuthCallbackPage } from '@/pages/AuthCallbackPage';
import { BreakGlassGuard } from '@/pages/clinical/BreakGlass';
import { HomePage } from '@/pages/HomePage';
import { LoginPage } from '@/pages/LoginPage';
import { createQueryClient } from '@/queryClient';
import { theme } from '@/theme';

// Split code by screen: users only load the screens for their role.
const EncounterPage = lazy(() => import('@/pages/clinical/EncounterPage').then((m) => ({ default: m.EncounterPage })));
const EncountersPage = lazy(() =>
  import('@/pages/clinical/EncountersPage').then((m) => ({ default: m.EncountersPage })),
);
const PatientDetailPage = lazy(() =>
  import('@/pages/clinical/PatientDetailPage').then((m) => ({ default: m.PatientDetailPage })),
);
const PatientsPage = lazy(() => import('@/pages/clinical/PatientsPage').then((m) => ({ default: m.PatientsPage })));
const ProfilePage = lazy(() => import('@/pages/patient/ProfilePage').then((m) => ({ default: m.ProfilePage })));
const NotificationPreferencesPage = lazy(() =>
  import('@/pages/patient/NotificationPreferencesPage').then((m) => ({ default: m.NotificationPreferencesPage })),
);
const ClaimRecordPage = lazy(() =>
  import('@/pages/patient/ClaimRecordPage').then((m) => ({ default: m.ClaimRecordPage })),
);
const RelativesPage = lazy(() => import('@/pages/patient/RelativesPage').then((m) => ({ default: m.RelativesPage })));
const RegisterPatientPage = lazy(() =>
  import('@/pages/staff/RegisterPatientPage').then((m) => ({ default: m.RegisterPatientPage })),
);
const SlotSearchPage = lazy(() =>
  import('@/pages/patient/SlotSearchPage').then((m) => ({ default: m.SlotSearchPage })),
);
const BookAppointmentPage = lazy(() =>
  import('@/pages/patient/BookAppointmentPage').then((m) => ({ default: m.BookAppointmentPage })),
);
const FindDoctorPage = lazy(() =>
  import('@/pages/patient/FindDoctorPage').then((m) => ({ default: m.FindDoctorPage })),
);
const MyAppointmentsPage = lazy(() =>
  import('@/pages/patient/MyAppointmentsPage').then((m) => ({ default: m.MyAppointmentsPage })),
);
const MyDocumentsPage = lazy(() =>
  import('@/pages/patient/MyDocumentsPage').then((m) => ({ default: m.MyDocumentsPage })),
);
const PrivacyPage = lazy(() => import('@/pages/patient/PrivacyPage').then((m) => ({ default: m.PrivacyPage })));
const MyAccessLogPage = lazy(() =>
  import('@/pages/patient/MyAccessLogPage').then((m) => ({ default: m.MyAccessLogPage })),
);
const ExtractionReviewPage = lazy(() =>
  import('@/pages/staff/ExtractionReviewPage').then((m) => ({ default: m.ExtractionReviewPage })),
);
const AssistantPage = lazy(() => import('@/pages/staff/AssistantPage').then((m) => ({ default: m.AssistantPage })));
const KnowledgeBasePage = lazy(() =>
  import('@/pages/staff/KnowledgeBasePage').then((m) => ({ default: m.KnowledgeBasePage })),
);
const AuditPage = lazy(() => import('@/pages/staff/AuditPage').then((m) => ({ default: m.AuditPage })));
const AiUsagePage = lazy(() => import('@/pages/staff/AiUsagePage').then((m) => ({ default: m.AiUsagePage })));
const StaffAccountsPage = lazy(() =>
  import('@/pages/staff/StaffAccountsPage').then((m) => ({ default: m.StaffAccountsPage })),
);
const QueuePage = lazy(() => import('@/pages/staff/QueuePage').then((m) => ({ default: m.QueuePage })));
const SchedulePage = lazy(() => import('@/pages/staff/SchedulePage').then((m) => ({ default: m.SchedulePage })));

/** Requires sign-in; when signed out, goes to /login and remembers the intended page. */
function Protected({ children }: { readonly children: ReactNode }) {
  const { user, loading } = useAuth();
  const location = useLocation();
  if (loading) return <Loading />;
  if (!user) return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />;
  return (
    <AppShell>
      <Suspense fallback={<Loading />}>{children}</Suspense>
    </AppShell>
  );
}

function NotFound() {
  const { t } = useTranslation();
  return (
    <div className="shp-page">
      <EmptyState title="404">{t('error.notFound')}</EmptyState>
    </div>
  );
}

const route = (roles: readonly Role[], element: ReactNode) => <RequireRole roles={roles}>{element}</RequireRole>;

export function AppRoutes() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route path="/auth/callback" element={<AuthCallbackPage />} />
      <Route
        path="/*"
        element={
          <Protected>
            <Routes>
              <Route index element={<HomePage />} />
              <Route path="profile" element={route(['patient'], <ProfilePage />)} />
              <Route path="notifications/preferences" element={route(['patient'], <NotificationPreferencesPage />)} />
              <Route path="claim-record" element={route(['patient'], <ClaimRecordPage />)} />
              <Route path="registration" element={route(['nurse'], <RegisterPatientPage />)} />
              <Route path="doctors" element={route(['patient', 'nurse'], <FindDoctorPage />)} />
              <Route path="slots" element={route(['patient', 'nurse'], <SlotSearchPage />)} />
              <Route path="book" element={route(['patient'], <BookAppointmentPage />)} />
              <Route path="booking" element={<Navigate to="/book" replace />} />
              <Route path="appointments" element={route(['patient'], <MyAppointmentsPage />)} />
              <Route path="documents" element={route(['patient'], <MyDocumentsPage />)} />
              <Route path="privacy" element={route(['patient'], <PrivacyPage />)} />
              <Route path="my-access-log" element={route(['patient'], <MyAccessLogPage />)} />
              <Route path="relatives" element={route(['patient'], <RelativesPage />)} />
              <Route path="queue" element={route(['nurse', 'doctor'], <QueuePage />)} />
              <Route path="schedule" element={route(['doctor', 'nurse', 'admin'], <SchedulePage />)} />
              <Route path="patients" element={route(['doctor', 'nurse'], <PatientsPage />)} />
              <Route path="patients/:id" element={route(['doctor', 'nurse'], <PatientDetailPage />)} />
              <Route path="encounters" element={route(['doctor', 'nurse'], <EncountersPage />)} />
              <Route path="encounters/:id" element={route(['doctor', 'nurse'], <EncounterPage />)} />
              <Route path="staff/extractions" element={route(['doctor', 'nurse'], <ExtractionReviewPage />)} />
              <Route path="staff/extractions/:id" element={route(['doctor', 'nurse'], <ExtractionReviewPage />)} />
              <Route path="assistant" element={route(['doctor', 'nurse'], <AssistantPage />)} />
              <Route path="knowledge" element={route(['admin'], <KnowledgeBasePage />)} />
              <Route path="ai-usage" element={route(['admin'], <AiUsagePage />)} />
              <Route path="staff-accounts" element={route(['admin'], <StaffAccountsPage />)} />
              <Route path="audit" element={route(['admin', 'dpo'], <AuditPage />)} />
              <Route path="*" element={<NotFound />} />
            </Routes>
          </Protected>
        }
      />
    </Routes>
  );
}

export function Providers(props: { readonly children: ReactNode; readonly queryClient?: QueryClient }) {
  const { i18n } = useTranslation();
  // One QueryClient for the whole app lifetime (recreating it on every render would lose the cache).
  const [client] = useState(() => props.queryClient ?? createQueryClient());
  return (
    <MantineProvider theme={theme}>
      <DatesProvider settings={{ locale: i18n.language, firstDayOfWeek: 1 }}>
        <Notifications position="top-right" />
        <QueryClientProvider client={client}>
          <AuthProvider>
            <BreakGlassGuard />
            {props.children}
          </AuthProvider>
        </QueryClientProvider>
      </DatesProvider>
    </MantineProvider>
  );
}

export function App(props: { readonly router?: Partial<RouterProps> }) {
  return (
    <Providers>
      <BrowserRouter {...props.router}>
        <AppRoutes />
      </BrowserRouter>
    </Providers>
  );
}
