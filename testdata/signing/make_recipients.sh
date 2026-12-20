#!/bin/sh
# Writes the certificates the public-key encryption tests encrypt for, with OpenSSL:
# recipient-a.pem (RSA 2048, "Eve Example") and recipient-b.pem (RSA 3072, "Fay Example"),
# self-signed, for key encipherment, with their keys.
# They are for tests only: the private keys are public, so protect nothing with them.
# Run from this directory: sh make_recipients.sh. Each run makes new keys, so the pinned
# SHA-256 of the test files changes; update the tests if you rerun it.
set -e
make() {  # name, bits, common name, serial
    openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:"$2" -out "$1-key.pem"
    openssl req -new -x509 -key "$1-key.pem" -subj "/CN=$3/O=PDFlib tests" -days 36500 -set_serial "$4" \
        -addext "keyUsage = critical, keyEncipherment, dataEncipherment" \
        -addext "basicConstraints = critical, CA:FALSE" -out "$1.pem"
}
make recipient-a 2048 "Eve Example" 4671
make recipient-b 3072 "Fay Example" 4672
