locals {
  reuse = var.existing_instance_id != null
  tags  = merge(var.tags, { project = "shp" })

  create_vm   = !local.reuse
  create_nsg  = local.create_vm || var.existing_vcn_id != null
  vcn_id      = local.create_vm ? oci_core_vcn.shp[0].id : var.existing_vcn_id
  instance_id = local.reuse ? var.existing_instance_id : oci_core_instance.shp[0].id

  cloud_init = <<-EOT
    #cloud-config
    package_update: true
    packages: [curl, ca-certificates, unattended-upgrades]
    write_files:
      - path: /opt/shp/install-k3d.sh
        permissions: "0750"
        encoding: b64
        content: ${var.bootstrap_script_b64 == "" ? base64encode("#!/bin/sh\nexit 0\n") : var.bootstrap_script_b64}
    runcmd:
      - [ sh, -c, "/opt/shp/install-k3d.sh" ]
  EOT
}

data "oci_objectstorage_namespace" "this" {
  compartment_id = var.compartment_ocid
}

data "oci_core_instance" "existing" {
  count       = local.reuse ? 1 : 0
  instance_id = var.existing_instance_id
}

# ---------------------------------------------------------------- network (own VCN, new VM mode only)

resource "oci_core_vcn" "shp" {
  count          = local.create_vm ? 1 : 0
  compartment_id = var.compartment_ocid
  display_name   = "shp-vcn"
  cidr_blocks    = ["10.77.0.0/24"]
  dns_label      = "shp"
  freeform_tags  = local.tags
}

resource "oci_core_internet_gateway" "shp" {
  count          = local.create_vm ? 1 : 0
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.shp[0].id
  display_name   = "shp-igw"
  freeform_tags  = local.tags
}

resource "oci_core_route_table" "shp" {
  count          = local.create_vm ? 1 : 0
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.shp[0].id
  display_name   = "shp-rt"
  freeform_tags  = local.tags

  route_rules {
    destination       = "0.0.0.0/0"
    destination_type  = "CIDR_BLOCK"
    network_entity_id = oci_core_internet_gateway.shp[0].id
  }
}

# Empty security list: access is controlled only by the SHP network security group.
resource "oci_core_security_list" "shp" {
  count          = local.create_vm ? 1 : 0
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.shp[0].id
  display_name   = "shp-sl-empty"
  freeform_tags  = local.tags
}

resource "oci_core_subnet" "shp" {
  count                      = local.create_vm ? 1 : 0
  compartment_id             = var.compartment_ocid
  vcn_id                     = oci_core_vcn.shp[0].id
  display_name               = "shp-subnet"
  cidr_block                 = "10.77.0.0/24"
  dns_label                  = "shp"
  route_table_id             = oci_core_route_table.shp[0].id
  security_list_ids          = [oci_core_security_list.shp[0].id]
  prohibit_public_ip_on_vnic = false
  freeform_tags              = local.tags
}

# ---------------------------------------------------------------- network security group (both modes)

resource "oci_core_network_security_group" "shp" {
  count          = local.create_nsg ? 1 : 0
  compartment_id = var.compartment_ocid
  vcn_id         = local.vcn_id
  display_name   = "shp-nsg"
  freeform_tags  = local.tags
}

resource "oci_core_network_security_group_security_rule" "web" {
  for_each                  = local.create_nsg ? toset(["80", "443"]) : toset([])
  network_security_group_id = oci_core_network_security_group.shp[0].id
  direction                 = "INGRESS"
  protocol                  = "6"
  source                    = "0.0.0.0/0"
  source_type               = "CIDR_BLOCK"
  description               = "SHP public web ${each.key}"

  tcp_options {
    destination_port_range {
      min = tonumber(each.key)
      max = tonumber(each.key)
    }
  }
}

resource "oci_core_network_security_group_security_rule" "ssh" {
  for_each                  = local.create_nsg ? toset(var.admin_cidrs) : toset([])
  network_security_group_id = oci_core_network_security_group.shp[0].id
  direction                 = "INGRESS"
  protocol                  = "6"
  source                    = each.key
  source_type               = "CIDR_BLOCK"
  description               = "SHP admin SSH"

  tcp_options {
    destination_port_range {
      min = 22
      max = 22
    }
  }
}

resource "oci_core_network_security_group_security_rule" "egress" {
  count                     = local.create_nsg ? 1 : 0
  network_security_group_id = oci_core_network_security_group.shp[0].id
  direction                 = "EGRESS"
  protocol                  = "all"
  destination               = "0.0.0.0/0"
  destination_type          = "CIDR_BLOCK"
  description               = "SHP egress (narrowed per service by NetworkPolicy)"
}

# ---------------------------------------------------------------- VM (new VM mode only)

resource "oci_core_instance" "shp" {
  count               = local.create_vm ? 1 : 0
  compartment_id      = var.compartment_ocid
  availability_domain = var.availability_domain
  display_name        = "shp-vm"
  shape               = "VM.Standard.A1.Flex"
  freeform_tags       = local.tags

  shape_config {
    ocpus         = var.ocpus
    memory_in_gbs = var.memory_gb
  }

  source_details {
    source_type             = "image"
    source_id               = var.image_id
    boot_volume_size_in_gbs = var.boot_volume_gb
  }

  create_vnic_details {
    subnet_id        = oci_core_subnet.shp[0].id
    assign_public_ip = true
    nsg_ids          = [oci_core_network_security_group.shp[0].id]
    display_name     = "shp-vnic"
  }

  metadata = {
    ssh_authorized_keys = var.ssh_public_key
    user_data           = base64encode(local.cloud_init)
  }

  lifecycle {
    ignore_changes = [source_details[0].source_id, metadata["user_data"]]
  }
}

resource "oci_core_volume" "data" {
  count               = local.create_vm && var.data_volume_gb > 0 ? 1 : 0
  compartment_id      = var.compartment_ocid
  availability_domain = var.availability_domain
  display_name        = "shp-data"
  size_in_gbs         = var.data_volume_gb
  freeform_tags       = local.tags
}

resource "oci_core_volume_attachment" "data" {
  count           = local.create_vm && var.data_volume_gb > 0 ? 1 : 0
  attachment_type = "paravirtualized"
  instance_id     = oci_core_instance.shp[0].id
  volume_id       = oci_core_volume.data[0].id
  display_name    = "shp-data-attachment"
}

# ---------------------------------------------------------------- object storage

resource "oci_objectstorage_bucket" "backup" {
  compartment_id = var.compartment_ocid
  namespace      = data.oci_objectstorage_namespace.this.namespace
  name           = "shp-backup"
  access_type    = "NoPublicAccess"
  versioning     = "Enabled"
  freeform_tags  = local.tags
}

resource "oci_objectstorage_bucket" "terraform_state" {
  compartment_id = var.compartment_ocid
  namespace      = data.oci_objectstorage_namespace.this.namespace
  name           = "shp-tfstate"
  access_type    = "NoPublicAccess"
  versioning     = "Enabled"
  freeform_tags  = local.tags
}

resource "oci_objectstorage_object_lifecycle_policy" "backup" {
  namespace = data.oci_objectstorage_namespace.this.namespace
  bucket    = oci_objectstorage_bucket.backup.name

  rules {
    name        = "shp-expire-backups"
    action      = "DELETE"
    is_enabled  = true
    time_amount = var.backup_retention_days
    time_unit   = "DAYS"
    target      = "objects"
  }
}

# ---------------------------------------------------------------- vault and instance principal

resource "oci_kms_vault" "shp" {
  compartment_id = var.compartment_ocid
  display_name   = "shp-vault"
  vault_type     = "DEFAULT"
  freeform_tags  = local.tags
}

resource "oci_kms_key" "shp" {
  compartment_id      = var.compartment_ocid
  display_name        = "shp-key"
  management_endpoint = oci_kms_vault.shp.management_endpoint
  protection_mode     = "SOFTWARE"
  freeform_tags       = local.tags

  key_shape {
    algorithm = "AES"
    length    = 32
  }
}

resource "oci_identity_dynamic_group" "shp" {
  compartment_id = var.tenancy_ocid
  name           = "shp-vm"
  description    = "SHP VM instance principal"
  matching_rule  = "instance.id = '${local.instance_id}'"
  freeform_tags  = local.tags
}

resource "oci_identity_policy" "shp" {
  compartment_id = var.compartment_ocid
  name           = "shp-vm-policy"
  description    = "SHP VM: read its secrets, write its backups"
  freeform_tags  = local.tags

  statements = [
    "Allow dynamic-group ${oci_identity_dynamic_group.shp.name} to read secret-family in compartment id ${var.compartment_ocid} where target.vault.id = '${oci_kms_vault.shp.id}'",
    "Allow dynamic-group ${oci_identity_dynamic_group.shp.name} to manage objects in compartment id ${var.compartment_ocid} where target.bucket.name = '${oci_objectstorage_bucket.backup.name}'",
  ]
}

# ---------------------------------------------------------------- budget

resource "oci_budget_budget" "shp" {
  count          = var.budget_amount > 0 && var.budget_alert_email != "" ? 1 : 0
  compartment_id = var.tenancy_ocid
  amount         = var.budget_amount
  reset_period   = "MONTHLY"
  display_name   = "shp-budget"
  target_type    = "COMPARTMENT"
  targets        = [var.compartment_ocid]
  freeform_tags  = local.tags
}

resource "oci_budget_alert_rule" "shp" {
  count          = var.budget_amount > 0 && var.budget_alert_email != "" ? 1 : 0
  budget_id      = oci_budget_budget.shp[0].id
  display_name   = "shp-budget-alert"
  type           = "ACTUAL"
  threshold      = 100
  threshold_type = "PERCENTAGE"
  recipients     = var.budget_alert_email
  message        = "SHP spend reached the monthly budget."
}
