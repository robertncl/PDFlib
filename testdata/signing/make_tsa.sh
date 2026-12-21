#!/bin/sh
# Writes the time stamp authority's key and certificate the time stamp tests use, and
# tsa.cnf, with which "openssl ts -reply" acts as that authority.
# They are for tests only: the private key is public, so trust nothing it signs.
# Run from this directory: sh make_tsa.sh. Then run make_timestamps.py, since the
# recorded answers are signed with this key.
set -e
cat > tsa-cert.cnf <<'CNF'
[req]
distinguished_name = dn
prompt = no
[dn]
CN = PDFlib Test TSA
O = PDFlib tests
[tsa]
basicConstraints = critical, CA:FALSE
keyUsage = critical, digitalSignature
extendedKeyUsage = critical, timeStamping
subjectKeyIdentifier = hash
CNF
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out tsa-key.pem
openssl req -new -x509 -key tsa-key.pem -days 36500 -config tsa-cert.cnf -extensions tsa -set_serial 7 -out tsa.pem
rm tsa-cert.cnf
