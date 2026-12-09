#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# usage: probe.sh port outdir ; hits PetClinic endpoints, saves normalised bodies and status codes
P=$1; O=$2; mkdir -p $O
req() { n=$1; shift; curl -s -o $O/$n.body -w "%{http_code}\n" "$@" > $O/$n.code; }
req home localhost:$P/
req owners-all "localhost:$P/owners?page=1"
req owners-find "localhost:$P/owners?lastName=Davis"
req owners-none "localhost:$P/owners?lastName=Nobody"
req owner-1 localhost:$P/owners/1
req owner-6 localhost:$P/owners/6
req owner-new-form localhost:$P/owners/new
req owner-post -X POST localhost:$P/owners/new -d "firstName=Ann&lastName=Tester&address=1+Main&city=Dhaka&telephone=0123456789"
req owner-post-bad -X POST localhost:$P/owners/new -d "firstName=&lastName=&address=&city=&telephone=x"
req owner-edit -X POST localhost:$P/owners/1/edit -d "firstName=George&lastName=Franklin&address=110+W.+Liberty+St.&city=Madison&telephone=6085551023"
req pet-new -X POST localhost:$P/owners/1/pets/new -d "name=Rex&birthDate=2020-01-02&type=dog"
req pet-new-bad -X POST localhost:$P/owners/1/pets/new -d "name=&birthDate=&type="
req visit-new -X POST "localhost:$P/owners/1/pets/1/visits/new" -d "date=2026-12-01&description=checkup"
req owner-1-after localhost:$P/owners/1
req vets localhost:$P/vets.html
req vets-json -H "Accept: application/json" localhost:$P/vets
req owners-find-after "localhost:$P/owners?lastName=Tester"
req missing localhost:$P/owners/9999
