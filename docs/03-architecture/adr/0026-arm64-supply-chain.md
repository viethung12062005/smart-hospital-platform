# ADR-0026: arm64 images, built and signed in GitHub Actions, stored in GHCR

## Status
**Accepted (2026-12-17)**, decided by the AI agent under delegation from the repository owner. No human Solution Architect
review took place. Task ARC-27. Depends on [ADR-0021](0021-single-oci-vm-k3s.md). It amends
[ADR-0009](0009-cicd-ephemeral-environments.md).

## Context
The node is arm64 (Ampere A1). Images are built for amd64 and pushed to Azure Container Registry with Azure OIDC, which goes
away. The repositories are public.

## Decision
- **Registry:** GitHub Container Registry (GHCR), pushing with the workflow token.
- **Platforms:** own images are built for **arm64** on GitHub-hosted arm runners, without emulation. amd64 is added only where
  local development needs a published image. Third-party images are used only if they publish arm64.
- **Gates unchanged:** vulnerability scan (block High and Critical with a fix), SBOM, cosign keyless signature (GitHub OIDC);
  deployment by digest.
- **Pull path on k3d:** the k3d node's containerd pulls from GHCR by digest. Images are not pulled by the host Docker, not
  imported with `k3d image import` and not mirrored by a local registry, so each image exists once on the disk (ADR-0021).
  Old image versions are removed by kubelet image garbage collection (thresholds in
  [oci-k3d-runtime.md](../../04-devops/oci-k3d-runtime.md) §5).
- **External probe:** a scheduled GitHub Actions workflow checks the public URL from outside the VM
  ([oci-observability.md](../../04-devops/oci-observability.md) §6).
- **Admission:** Kyverno allows only images from the project's registry path signed by its workflows.
- **No self-hosted runner on the VM:** a public repository would let pull request code run next to the data.
- Reusable workflows are released with a tag in the templates repository, and callers pin it (CIT-03).

## Alternatives considered
| Option | Conclusion |
|---|---|
| OCI Container Registry | Rejected: one more credential in CI, no advantage for public images |
| Cross-build with QEMU on amd64 runners | Rejected as default: slow, and runtime faults appear only on the node |
| Self-hosted runner on the A1 VM | Rejected: security, see above |

## Consequences
- Native dependencies must be proven on arm64 (LightGBM, Python wheels for the images' interpreter): CIT-16.
- Availability of GitHub arm runners for these repositories is **not verified yet** (CIT-03).
- Publishing images in a public registry exposes their contents: they must stay free of secrets and real data, as today.
