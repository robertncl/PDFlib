#!/bin/sh
# Writes what the tests of elliptic-curve and OAEP recipients use, with OpenSSL: recipient-c.pem
# (P-384, "Gus Example"), self-signed, with its key, and CMS envelopes of the text
# "twenty-four bytes here!!" that pdflib must open:
#   envelope-ecdh.der       for recipient-c, as OpenSSL does it by default
#   envelope-cofactor.der   for ec521-signer by key identifier: cofactor ECDH, SHA-512, AES-128 wrap
#   envelope-oaep.der       for recipient-a: OAEP with SHA-256
#   envelope-label.der      for recipient-a: OAEP with SHA-384, MGF1 with SHA-1 and a label
# They are for tests only: the private keys are public, so protect nothing with them.
# Run from this directory: sh make_envelopes.sh. Each run makes a new key, so the pinned SHA-256
# of the test files changes; update the tests if you rerun it.
set -e
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-384 -out recipient-c-key.pem
openssl req -new -x509 -key recipient-c-key.pem -subj "/CN=Gus Example/O=PDFlib tests" -days 36500 -set_serial 4673 \
    -addext "keyUsage = critical, keyAgreement" -addext "basicConstraints = critical, CA:FALSE" -out recipient-c.pem
seal() {  # name, then options
    name=$1
    shift
    printf 'twenty-four bytes here!!' | openssl cms -encrypt -binary -outform DER -aes256 -out "envelope-$name.der" "$@"
}
seal ecdh -recip recipient-c.pem
seal cofactor -keyid -aes128-wrap -recip ec521-signer.pem -keyopt ecdh_kdf_md:sha512 -keyopt ecdh_cofactor_mode:1
seal oaep -recip recipient-a.pem -keyopt rsa_padding_mode:oaep -keyopt rsa_oaep_md:sha256
seal label -recip recipient-a.pem -keyopt rsa_padding_mode:oaep -keyopt rsa_oaep_md:sha384 \
    -keyopt rsa_mgf1_md:sha1 -keyopt rsa_oaep_label:70646600
