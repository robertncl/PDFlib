#!/bin/sh
# Writes the keys and certificates the signature tests use, with OpenSSL.
# They are for tests only: the private keys are public, so trust nothing they sign.
# Run from this directory: sh make_keys.sh. Each run makes new keys, so the
# pinned SHA-256 of signed test files changes; update the tests if you rerun it.
set -e
cat > ca.cnf <<'CNF'
[req]
distinguished_name = dn
prompt = no
[dn]
CN = PDFlib Test CA
O = PDFlib tests
[ca]
basicConstraints = critical, CA:TRUE
keyUsage = critical, keyCertSign, cRLSign
subjectKeyIdentifier = hash
[signer]
basicConstraints = critical, CA:FALSE
keyUsage = critical, digitalSignature, nonRepudiation
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
CNF
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out ca-key.pem
openssl req -new -x509 -key ca-key.pem -days 36500 -config ca.cnf -extensions ca -set_serial 1 -out ca.pem
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out signer-key.pem
openssl req -new -key signer-key.pem -subj "/CN=Ann Example/O=PDFlib tests" -out signer.csr
openssl x509 -req -in signer.csr -CA ca.pem -CAkey ca-key.pem -set_serial 4660 -days 36500 \
    -extfile ca.cnf -extensions signer -out signer.pem
openssl rsa -in signer-key.pem -traditional -out signer-key-pkcs1.pem
openssl pkcs12 -export -inkey signer-key.pem -in signer.pem -certfile ca.pem -passout pass:test -out signer.p12
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out other-key.pem
rm signer.csr ca.cnf ca-key.pem
