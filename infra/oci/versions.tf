terraform {
  required_version = ">= 1.5.0"

  required_providers {
    oci = {
      source  = "oracle/oci"
      version = "~> 6.0"
    }
  }
}

# Credentials come from the standard OCI environment or config file of the person who applies.
# Nothing secret is stored in this repository.
provider "oci" {
  region = var.region
}
