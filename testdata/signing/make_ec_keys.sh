#!/bin/sh
# Writes the EC keys and certificates the ECDSA signature tests use, with OpenSSL.
# They are for tests only: the private keys are public, so trust nothing they sign.
# Run from this directory: sh make_ec_keys.sh. Each run makes new keys, so the
# pinned SHA-256 of signed test files changes; update the tests if you rerun it.
set -e
cat > ec.cnf <<'CNF'
[req]
distinguished_name = dn
prompt = no
[dn]
CN = PDFlib Test EC CA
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
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-384 -out ec-ca-key.pem
openssl req -new -x509 -key ec-ca-key.pem -days 36500 -config ec.cnf -extensions ca -set_serial 2 -out ec-ca.pem
# P-256 signer: the key as PKCS #8 and as SEC 1 (EC PRIVATE KEY).
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out ec-signer-key.pem
openssl ec -in ec-signer-key.pem -out ec-signer-key-sec1.pem
openssl req -new -key ec-signer-key.pem -subj "/CN=Bao Example/O=PDFlib tests" -out ec.csr
openssl x509 -req -in ec.csr -CA ec-ca.pem -CAkey ec-ca-key.pem -set_serial 4661 -days 36500 \
    -extfile ec.cnf -extensions signer -out ec-signer.pem
# P-521 signer.
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-521 -out ec521-signer-key.pem
openssl req -new -key ec521-signer-key.pem -subj "/CN=Chi Example/O=PDFlib tests" -out ec.csr
openssl x509 -req -in ec.csr -CA ec-ca.pem -CAkey ec-ca-key.pem -set_serial 4662 -days 36500 \
    -extfile ec.cnf -extensions signer -out ec521-signer.pem
rm ec.csr ec.cnf ec-ca-key.pem
