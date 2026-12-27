/** The parts of a FHIR search answer that the NFR attack measurements read. */

/** A FHIR resource as far as these tests read it. */
export interface Res {
  readonly resourceType?: string;
  readonly id?: string;
  readonly status?: string;
  readonly start?: string;
  readonly participant?: readonly { readonly actor?: { readonly reference?: string } }[];
  readonly [key: string]: unknown;
}

export interface BundleJson {
  readonly entry?: readonly { readonly resource?: Res }[];
}

/** Resources of a search bundle. */
export function entries(bundle: BundleJson): Res[] {
  return (bundle.entry ?? []).flatMap((e) => (e.resource ? [e.resource] : []));
}
