"""Sign a BasBoost OTA package. Keep the private key outside this repository."""
from pathlib import Path
from hashlib import sha256
import struct
import sys
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec, utils

root = Path(__file__).resolve().parent
keyfile = Path.home() / '.basboost' / 'ota.pem'
pubfile = root / 'src' / 'public_key.h'
if sys.argv[1:] == ['init']:
    keyfile.parent.mkdir(mode=0o700, exist_ok=True)
    key = ec.generate_private_key(ec.SECP256R1())
    with keyfile.open('xb') as f:
        f.write(key.private_bytes(ser.Encoding.PEM, ser.PrivateFormat.PKCS8, ser.NoEncryption()))
    keyfile.chmod(0o600)
else:
    key = ser.load_pem_private_key(keyfile.read_bytes(), password=None)
pub = key.public_key().public_bytes(ser.Encoding.PEM, ser.PublicFormat.SubjectPublicKeyInfo).decode()
header = 'static const char otaKey[] = R"KEY(' + pub + ')KEY";\n'
if sys.argv[1:] == ['init']:
    pubfile.write_text(header, encoding='ascii', newline='\n')
    sys.exit(0)
if pubfile.read_text() != header:
    raise ValueError('Wrong signing key')
version = int((root / 'src/version.h').read_text().split()[-1])
image = (root / '.pio/build/bench/firmware.bin').read_bytes()
if not 0 < len(image) <= 0x140000 or image[0] != 0xe9:
    raise ValueError('Unexpected image')
manifest = struct.pack('<4sII', b'BBC3', version, len(image)) + sha256(image).digest()
signature = key.sign(manifest, ec.ECDSA(hashes.SHA256()))
key.public_key().verify(signature, manifest, ec.ECDSA(hashes.SHA256()))
r, s = utils.decode_dss_signature(signature)
package = manifest + r.to_bytes(32, 'big') + s.to_bytes(32, 'big') + image
(root / 'BasBoost-esp32c3.bin').write_bytes(package)
print('OTA', version, len(package), sha256(package).hexdigest())
