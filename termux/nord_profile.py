"""Convert only NordVPN manual TCP profiles. Do not execute arbitrary .ovpn options."""
import ipaddress
import re
import shlex
import ssl

TCP = ("tcp", "tcp-client", "tcp4", "tcp4-client")
SERVER_PORTS = (80, 443)

# OpenVPN for Android converts "def1" to Use default Route (/0). Its
# importer consumes !ipv4 to leave that toggle off and block-local to
# disable automatic LAN exclusions. Both halves still use the VPN gateway.
# Keep the trailing space in "route " so route-gateway survives the filter.
ANDROID_ROUTES = (
    "redirect-gateway !ipv4 block-local",
    "route 0.0.0.0 128.0.0.0 vpn_gateway",
    "route 128.0.0.0 128.0.0.0 vpn_gateway",
    'pull-filter ignore "redirect-gateway"',
    'pull-filter ignore "redirect-private"',
    'pull-filter ignore "route "',
    'pull-filter ignore "route-ipv6"',
    'pull-filter ignore "ifconfig-ipv6"',
    'pull-filter ignore "dhcp-option DNS6"',
)


def require(ok, message="Unsupported or unsafe NordVPN TCP profile"):
    if not ok:
        raise ValueError(message)


def material(name, value):
    # Rebuild data blocks from the known grammar, stripping comments.
    if name == "ca":
        require(re.fullmatch(r"-----BEGIN CERTIFICATE-----\n(?:[A-Za-z0-9+/=]+\n)+-----END CERTIFICATE-----", value),
                "Expected one inline CA certificate")
        try:
            ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT).load_verify_locations(cadata=value)
        except (ValueError, ssl.SSLError):
            raise ValueError("Invalid inline CA certificate") from None
    else:
        require(re.fullmatch(r"-----BEGIN OpenVPN Static key V1-----\n(?:[a-fA-F0-9]{32}\n){16}-----END OpenVPN Static key V1-----", value),
                "Expected an inline OpenVPN static key")
    return f"<{name}>\n{value}\n</{name}>"


def directive(line):
    # Accept quoted arguments and trailing OpenVPN comments. Only approved
    # values are re-emitted. No paths or shell-style line continuations.
    data = re.split(r"[ \t]+[;#]", line, maxsplit=1)[0]
    require("\\" not in data, "PROFILE_SYNTAX · Unexpected escape")
    try:
        fields = shlex.split(data, comments=False, posix=True)
    except ValueError:
        raise ValueError("PROFILE_SYNTAX · Unclosed quote") from None
    require(fields and all(fields), "PROFILE_SYNTAX · Empty option or argument")
    return fields[0], fields[1:]


def server(options):
    remote = options.pop("remote", "").split()
    require(remote, "REMOTE_MISSING · Select the original NordVPN TCP file")
    require(len(remote) <= 3, "REMOTE_FIELDS · Too many arguments on the remote line")
    if len(remote) == 3:
        require(remote[2] in TCP, "REMOTE_PROTO · Select TCP, not UDP")
    ports = [options.pop(field) for field in ("rport", "port") if field in options]
    if len(remote) >= 2:
        ports.append(remote[1])
    require(ports, "REMOTE_PORT_MISSING · No explicit TCP port")
    require(all(re.fullmatch("[0-9]{1,5}", p) for p in ports),
            "REMOTE_PORT_INVALID · Expected a numeric TCP port")
    require(len(set(ports)) == 1, "REMOTE_PORT_CONFLICT · Different TCP ports specified")
    require(ports[0] in {str(p) for p in SERVER_PORTS},
            f"REMOTE_PORT_UNSUPPORTED · TCP {ports[0]} · Use TCP 80 or 443")
    try:
        addr = ipaddress.IPv4Address(remote[0])
    except ValueError:
        raise ValueError("REMOTE_ADDRESS · Expected a numeric IPv4 address") from None
    require(addr.is_global and not addr.is_multicast and not addr.is_reserved,
            "REMOTE_ADDRESS · Expected public IPv4")
    return str(addr), int(ports[0])


def server_identity(args):
    # OpenVPN defaults to matching the whole subject. Stripping "CN=" and
    # switching to "name" would also accept a cert with additional DN fields.
    require(args, "IDENTITY_MISSING · Expected verify-x509-name in the original TCP profile")
    if args[1:] == ["name"]:
        host = args[0]
    elif args[1:] in ([], ["subject"]) and args[0].startswith("CN="):
        host = args[0][3:]
    else:
        raise ValueError("IDENTITY_FORMAT · Expected an exact server name or CN= subject")
    label = r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
    require(len(host) <= 253 and re.fullmatch(rf"(?:{label}\.)+nordvpn\.com", host, re.ASCII | re.I),
            "IDENTITY_HOST · Expected an exact NordVPN server hostname")
    return " ".join(args)


def convert(source, port):
    require(isinstance(port, int) and 1 <= port <= 65535)
    require(len(source) <= 131072 and "\x00" not in source)
    options, blocks = {}, {}
    lines = iter(source.lstrip("\ufeff").splitlines())
    for raw in lines:
        line = raw.strip()
        if not line or line.startswith(("#", ";")):
            continue
        if line in ("<ca>", "<tls-auth>", "<tls-crypt>"):
            name = line[1:-1]
            require(name not in blocks)
            value = []
            for raw in lines:
                part = raw.strip()
                if part == f"</{name}>":
                    break
                if part and not part.startswith(("#", ";")):
                    value.append(part)
            else:
                raise ValueError("Missing inline block terminator")
            blocks[name] = material(name, "\n".join(value))
            continue
        key, args = directive(line)
        require(key not in options, "Duplicate option or multiple servers. Use a single NordVPN TCP file.")
        options[key] = args if key == "verify-x509-name" else " ".join(args)
    require(options.pop("client", None) == "" and options.pop("dev", None) == "tun")
    require(options.pop("proto", None) in TCP,
            "Use the manual OpenVPN TCP profile, not UDP")
    endpoint = server(options)
    identity = server_identity(options.pop("verify-x509-name", None))
    require(options.pop("remote-cert-tls", None) == "server" and options.pop("auth-user-pass", None) == "",
            "Expected server authentication and a credential prompt")
    require(set(blocks) in ({"ca", "tls-auth"}, {"ca", "tls-crypt"}), "Missing CA or TLS protection")
    if "tls-auth" in blocks:
        require(options.pop("key-direction", None) == "1", "Expected tls-auth direction 1")
    # Rebuild only known directives. No comments, alternative destinations,
    # remote control, external commands or supplied credential paths.
    output = ["client", "dev tun", "proto tcp-client", f"remote 127.0.0.1 {port}",
              "nobind", "persist-key", "persist-tun", *ANDROID_ROUTES,
              "ping 15", "ping-restart 90", "remote-cert-tls server",
              "verify-x509-name " + identity, "auth-user-pass", "verb 3"]
    for field in ("nobind", "persist-key", "persist-tun", "pull",
                  "remote-random", "ping-timer-rem", "fast-io", "auth-nocache"):
        require(options.pop(field, "") == "")
    for field, pattern in {"ping": r"\d{1,4}", "ping-restart": r"\d{1,5}", "verb": r"[0-6]",
                           "resolv-retry": r"infinite|\d{1,4}"}.items():
        if field in options:
            require(re.fullmatch(pattern, options.pop(field)))
    safe = {"cipher": r"AES-256-(?:CBC|GCM)", "auth": r"SHA(?:512|384|256)",
            "tun-mtu": r"1[0-5][0-9]{2}", "tun-mtu-extra": r"[0-9]{1,3}",
            "mssfix": r"1[0-5][0-9]{2}", "reneg-sec": r"[0-9]{1,6}",
            "tls-version-min": r"1\.[23]", "comp-lzo": "no",
            "data-ciphers": r"(?:AES-(?:128|256)-GCM|CHACHA20-POLY1305|AES-256-CBC)(?::(?:AES-(?:128|256)-GCM|CHACHA20-POLY1305|AES-256-CBC))*"}
    for name, value in options.items():
        require(name in safe and re.fullmatch(safe[name], value, re.ASCII),
                "Unrecognized or unsafe option. Use a new official NordVPN TCP profile.")
        output.append(f"{name} {value}")
    output.append(blocks["ca"])
    if "tls-auth" in blocks:
        output.extend(["key-direction 1", blocks["tls-auth"]])
    else:
        output.append(blocks["tls-crypt"])
    return "\n".join(output) + "\n", endpoint
