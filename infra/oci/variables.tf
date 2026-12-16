variable "region" {
  description = "OCI region."
  type        = string
}

variable "tenancy_ocid" {
  description = "Tenancy OCID (needed for the dynamic group, which lives at tenancy level)."
  type        = string
}

variable "compartment_ocid" {
  description = "Compartment that holds every SHP resource."
  type        = string
}

variable "availability_domain" {
  description = "Availability domain name for the VM and block volume (new VM mode only)."
  type        = string
  default     = null
}

variable "existing_instance_id" {
  description = "OCID of an existing VM to reuse. null creates a new SHP VM. When set, no instance, VNIC, subnet or security list is created, changed or imported."
  type        = string
  default     = null
}

variable "existing_vcn_id" {
  description = "VCN of the reused VM. Only used in reuse mode, to create the SHP network security group (not attached by Terraform)."
  type        = string
  default     = null
}

variable "admin_cidrs" {
  description = "CIDR blocks allowed to reach SSH (22). No default: an empty list opens nothing."
  type        = list(string)
  default     = []

  validation {
    condition     = !contains(var.admin_cidrs, "0.0.0.0/0")
    error_message = "admin_cidrs must not contain 0.0.0.0/0."
  }
}

variable "ssh_public_key" {
  description = "SSH public key installed on the new VM (public key only)."
  type        = string
  default     = null
}

variable "ocpus" {
  description = "A1 OCPUs."
  type        = number
  default     = 4
}

variable "memory_gb" {
  description = "A1 memory in GB."
  type        = number
  default     = 24
}

variable "boot_volume_gb" {
  description = "Boot volume size in GB (docs/04-devops/oci-k3d-runtime.md section 5). OCI volumes cannot shrink."
  type        = number
  default     = 50
}

variable "data_volume_gb" {
  description = "Optional extra block volume mounted at /srv/shp/storage. 0 creates none; add one only after IAC-25 measures the need."
  type        = number
  default     = 0
}

variable "image_id" {
  description = "OCID of an Ubuntu 22.04/24.04 aarch64 platform image (new VM mode only)."
  type        = string
  default     = null
}

variable "bootstrap_script_b64" {
  description = "Optional base64 of bootstrap/install-k3d.sh run by cloud-init. Empty means cloud-init only prepares the VM."
  type        = string
  default     = ""
}

variable "budget_amount" {
  description = "Monthly budget alert threshold in the tenancy currency. 0 disables the budget."
  type        = number
  default     = 1
}

variable "budget_alert_email" {
  description = "Recipient of budget alerts. Supply at apply time; never commit a real address."
  type        = string
  default     = ""
}

variable "backup_retention_days" {
  description = "Days before backup objects expire."
  type        = number
  default     = 35
}

variable "tags" {
  description = "Extra freeform tags. project=shp is always set."
  type        = map(string)
  default     = {}
}

check "new_vm_inputs" {
  assert {
    condition     = var.existing_instance_id != null || (var.availability_domain != null && var.image_id != null && var.ssh_public_key != null)
    error_message = "A new VM needs availability_domain, image_id and ssh_public_key; or set existing_instance_id."
  }
}
