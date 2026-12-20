#!/bin/sh
# Writes what the long-term validation tests use, with OpenSSL: a CA (ltv-ca.pem, and its key,
# so that OpenSSL can answer for it), a signer whose certificate names an OCSP responder, the CA's
# certificate and a CRL (ltv-signer.pem, ltv-signer-key.pem), OpenSSL's OCSP request for that
# certificate (ltv-ocsp-request.der, SHA-1, no nonce), the CA's answer to it (ltv-ocsp.der:
# good) and the CA's CRL (ltv.crl, revoking serial 0x99).
# They are for tests only: the private keys are public, so trust nothing they sign.
# Run from this directory: sh make_ltv.sh. Each run makes new keys and answers, so the
# pinned SHA-256 of the test files changes; update the tests if you rerun it.
set -e
work=$(mktemp -d)
cat > "$work/ltv.cnf" <<'CNF'
[req]
distinguished_name = dn
prompt = no
[dn]
CN = PDFlib Test LTV CA
O = PDFlib tests
[ca_ext]
basicConstraints = critical, CA:TRUE
keyUsage = critical, keyCertSign, cRLSign, digitalSignature
subjectKeyIdentifier = hash
[signer]
basicConstraints = critical, CA:FALSE
keyUsage = critical, digitalSignature, nonRepudiation
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
authorityInfoAccess = OCSP;URI:http://ocsp.pdflib.test/, caIssuers;URI:http://ca.pdflib.test/ltv-ca.cer
crlDistributionPoints = URI:http://crl.pdflib.test/ltv.crl
[ca]
default_ca = test_ca
[test_ca]
database = WORK/index.txt
crlnumber = WORK/crlnumber
default_md = sha256
default_crl_days = 36500
CNF
sed -i "s#WORK#$work#g" "$work/ltv.cnf"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out ltv-ca-key.pem
openssl req -new -x509 -key ltv-ca-key.pem -days 36500 -config "$work/ltv.cnf" -extensions ca_ext -set_serial 3 \
    -out ltv-ca.pem
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out ltv-signer-key.pem
openssl req -new -key ltv-signer-key.pem -subj "/CN=Dan Example/O=PDFlib tests" -out "$work/signer.csr"
openssl x509 -req -in "$work/signer.csr" -CA ltv-ca.pem -CAkey ltv-ca-key.pem -set_serial 4663 -days 36500 \
    -extfile "$work/ltv.cnf" -extensions signer -out ltv-signer.pem
# The CA's database: the signer is valid, serial 0x99 is revoked.
enddate=$(openssl x509 -in ltv-signer.pem -noout -enddate | sed 's/notAfter=//')
expiry=$(date -u -d "$enddate" +%y%m%d%H%M%SZ 2>/dev/null || echo 991231235959Z)
printf 'V\t%s\t\t1237\tunknown\t/CN=Dan Example/O=PDFlib tests\n' "$expiry" > "$work/index.txt"
printf 'R\t%s\t%s\t99\tunknown\t/CN=Revoked Example/O=PDFlib tests\n' "$expiry" "$(date -u +%y%m%d%H%M%SZ)" >> "$work/index.txt"
echo 01 > "$work/crlnumber"
openssl ocsp -issuer ltv-ca.pem -cert ltv-signer.pem -no_nonce -reqout ltv-ocsp-request.der
openssl ocsp -index "$work/index.txt" -rsigner ltv-ca.pem -rkey ltv-ca-key.pem -CA ltv-ca.pem \
    -reqin ltv-ocsp-request.der -respout ltv-ocsp.der -ndays 36500
openssl ca -gencrl -config "$work/ltv.cnf" -keyfile ltv-ca-key.pem -cert ltv-ca.pem -out "$work/crl.pem"
openssl crl -in "$work/crl.pem" -outform DER -out ltv.crl
rm -r "$work"
