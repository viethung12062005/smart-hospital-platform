import type { DocumentReference } from '@medplum/fhirtypes';

/**
 * FAKE documents for mock mode and tests (10-api-document.md): metadata only, no real file. An uploaded document passes
 * the scan on the second list after D2, so both states can be seen.
 */
export interface MockDocument {
  id: string;
  patientId: string;
  type: string;
  title: string;
  date: string;
  contentType: string;
  size: number;
  createdBy: string;
  state: 'pending-upload' | 'scanning' | 'available';
  released?: string;
  scanReads: number;
}

export interface MockUpload {
  uploadId: string;
  documentId: string;
  key: string;
  body: string;
  stored: boolean;
  completed: boolean;
}

const seed = (id: string, patientId: string, type: string, title: string, date: string, released?: string) => ({
  id,
  patientId,
  type,
  title,
  date,
  contentType: 'application/pdf',
  size: 48_213,
  createdBy: 'mock-nurse',
  state: 'available' as const,
  released,
  scanReads: 0,
});

export function seedDocuments(): MockDocument[] {
  return [
    seed('d-001', 'p-002', '11502-2', 'Kết quả xét nghiệm máu (mẫu)', '2025-06-12T03:30:00Z'),
    seed('d-002', 'p-002', '18748-4', 'Điện tâm đồ (mẫu)', '2024-11-05T08:15:00Z', '2024-11-06T02:00:00Z'),
    seed('d-003', 'p-001', '11502-2', 'Công thức máu (mẫu)', '2025-09-18T02:10:00Z', '2025-09-19T01:00:00Z'),
    seed('d-004', 'p-001', '57133-1', 'Giấy chuyển tuyến (mẫu)', '2025-10-02T07:45:00Z'),
  ];
}

/** As D3 and D4 return it: no `content` before the scan has passed, never a URL. */
export function toDocumentReference(d: MockDocument): DocumentReference {
  return {
    resourceType: 'DocumentReference',
    id: d.id,
    status: 'current',
    docStatus: d.state === 'available' ? 'final' : 'preliminary',
    type: { coding: [{ system: 'http://loinc.org', code: d.type }] },
    subject: { reference: `Patient/${d.patientId}` },
    date: d.date,
    description: d.title,
    ...(d.released && {
      extension: [
        {
          url: 'https://shp.example.org/fhir/StructureDefinition/released-to-patient',
          extension: [{ url: 'releasedAt', valueDateTime: d.released }],
        },
      ],
    }),
    content: (d.state === 'available'
      ? [{ attachment: { contentType: d.contentType, size: d.size, title: d.title, creation: d.date } }]
      : undefined) as DocumentReference['content'],
  } as DocumentReference;
}
