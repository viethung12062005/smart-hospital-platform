output "instance_id" {
  value = local.instance_id
}

output "public_ip" {
  description = "Public IP of the new VM; null in reuse mode."
  value       = local.create_vm ? oci_core_instance.shp[0].public_ip : null
}

output "nsg_id" {
  description = "SHP network security group. In reuse mode the owner attaches it to the VNIC by a separate reviewed change."
  value       = local.create_nsg ? oci_core_network_security_group.shp[0].id : null
}

output "backup_bucket" {
  value = oci_objectstorage_bucket.backup.name
}

output "vault_id" {
  value = oci_kms_vault.shp.id
}
