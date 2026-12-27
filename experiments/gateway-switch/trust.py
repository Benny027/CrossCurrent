"""Makes a Paper server take players only from the gateway, or makes it a normal server again.

python3 trust.py <paper-global.yml> [file with the secret]
"""
import re
import sys

path = sys.argv[1]
secret = open(sys.argv[2]).read().strip() if len(sys.argv) > 2 else ""
text = open(path).read()
settings = f"    enabled: {str(bool(secret)).lower()}\n    online-mode: true\n    secret: '{secret}'\n"
new, count = re.subn(r"(\n  velocity:\n)(?:    .*\n)+", lambda m: m[1] + settings, text)
if count != 1:
    sys.exit("Can't find the velocity settings in " + path)
if new != text:
    open(path, "w").write(new)
