# infra: OCI Terraform and k3d bootstrap

Implements [oci-k3d-runtime.md](../docs/04-devops/oci-k3d-runtime.md) (IAC-22, IAC-23, IAC-28, ENV-08).
Status: written and tested offline only. **Nothing was applied or run on a VM.** Pinned tool versions and the `docker-ce`
package pin are unverified against the registries.

- `oci/`: Terraform for SHP-owned resources, all named `shp-*` and tagged `project=shp`. `existing_instance_id` reuses a VM:
  then no instance, VNIC, subnet or security list is created. The owner runs `terraform plan`/`apply`; agents never do.
  Reuse mode creates the NSG only; attaching it to the VNIC is a separate, reviewed owner change.
  Email Delivery is not in this root yet (needs the owner's approved sender).
- `bootstrap/`: `install-k3d.sh`, `uninstall-k3d.sh`, `shp-up.sh`, `shp-down.sh`, `k3d-shp.yaml`. Each accepts `--plan`
  (print, change nothing) and acts only on cluster `shp` / `k3d-shp-*`.
- `tests/test-bootstrap.sh`: offline tests with stubbed `docker`, `k3d`, `kubectl`, `ss`.

Checks: `terraform -chdir=infra/oci fmt -check`, `terraform -chdir=infra/oci init -backend=false && terraform -chdir=infra/oci validate`
(needs network for the provider), `shellcheck -x -P SCRIPTDIR infra/bootstrap/*.sh infra/tests/*.sh`, `infra/tests/test-bootstrap.sh`.
