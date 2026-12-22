#!/bin/sh
# Writes pss-signer-key.pem and pss-signer.pem with OpenSSL: an RSA key that is for RSA-PSS with
# SHA-256 only (RFC 4055), and its self-signed certificate. They are for tests only: the private
# key is public, so trust nothing it signs. Run from this directory: sh make_pss.sh, and then
# python3 make_signed.py pss-only, which signs with the new key.
set -e
openssl genpkey -algorithm RSA-PSS -pkeyopt rsa_keygen_bits:2048 -pkeyopt rsa_pss_keygen_md:sha256 \
    -pkeyopt rsa_pss_keygen_mgf1_md:sha256 -pkeyopt rsa_pss_keygen_saltlen:32 -out pss-signer-key.pem
openssl req -new -x509 -key pss-signer-key.pem -days 36500 -set_serial 4670 -sha256 \
    -subj "/CN=Dan Example/O=PDFlib tests" -out pss-signer.pem
