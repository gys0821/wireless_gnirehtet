"""Profile checks. No account, external traffic, or private certificates."""
from pathlib import Path
import contextlib
import io
import ipaddress
import json
import re
import shlex
import ssl
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "termux"))
import nord_bridge


class ProfileTest(unittest.TestCase):
    def setUp(self):
        ca = ssl.DER_cert_to_PEM_cert(ssl.create_default_context().get_ca_certs(binary_form=True)[0])
        self.original = """client
dev tun
proto tcp
remote 8.8.8.8 443
resolv-retry infinite
remote-random
nobind
tun-mtu 1500
tun-mtu-extra 32
mssfix 1450
persist-key
persist-tun
ping 15
ping-restart 0
ping-timer-rem
reneg-sec 0
remote-cert-tls server
verify-x509-name us9999.nordvpn.com name
auth-user-pass
verb 3
pull
fast-io
cipher AES-256-CBC
auth SHA512
<ca>
""" + ca + """</ca>
key-direction 1
<tls-auth>
# comment
-----BEGIN OpenVPN Static key V1-----
""" + ("ab" * 16 + "\n") * 16 + """-----END OpenVPN Static key V1-----
</tls-auth>
"""

    def convert(self, source):
        return nord_bridge.profile(source, 31420, b'Z' * 32)

    def subject_profile(self):
        # Match the reported TCP 80 directive set, using test CA and key data.
        return """client
dev tun
proto tcp-client
remote 8.8.8.8 80
resolv-retry infinite
nobind
ping-timer-rem
reneg-sec 0
verify-x509-name CN=us9999.nordvpn.com
remote-cert-tls server
tls-version-min 1.2
auth-user-pass
verb 3
pull
""" + self.original[self.original.index("<ca>"):].replace("key-direction 1\n", "").replace("tls-auth", "tls-crypt")

    def test_tcp80_tls_crypt_preserves_exact_subject(self):
        for arg in ("CN=us9999.nordvpn.com", '"CN=us9999.nordvpn.com" subject',
                    "'CN=us9999.nordvpn.com' ; note"):
            with self.subTest(arg=arg):
                source = self.subject_profile().replace("CN=us9999.nordvpn.com", arg)
                output, endpoint = self.convert(source)
                self.assertEqual(endpoint, ("8.8.8.8", 80))
                suffix = " subject" if arg.endswith(" subject") else ""
                self.assertEqual(re.findall(r"(?m)^verify-x509-name .*", output),
                                 ["verify-x509-name CN=us9999.nordvpn.com" + suffix])
                self.assertIn("remote-cert-tls server\n", output)
                self.assertIn("tls-version-min 1.2\n", output)
                self.assertIn(source[source.index("<ca>"):].replace("# comment\n", ""), output)
                self.assertNotIn("key-direction", output)
                self.assertNotIn(endpoint[0], output)

    def test_reject_ambiguous_or_missing_identity_before_pairing(self):
        identity = "verify-x509-name CN=us9999.nordvpn.com"
        for arg in ("CN=us9999.nordvpn.com.invalid", "CN=us9999.nordvpn.com name",
                    "CN=us9999.nordvpn.com name-prefix", "CN=*.nordvpn.com", "CN=a..nordvpn.com",
                    "us9999.nordvpn.com", "us9999.nordvpn.com subject", "CN=untrusted.invalid",
                    "CN=us9999.nordvpn.com,CN=another.nordvpn.com", "CN=us9999.nordvpn.com subject extra",
                    '"us9999.nordvpn.com name"', "CN=us9999.nordvpn.com\n" + identity,
                    "CN=us9999.nordvpn.com\nx509-username-field emailAddress", ""):
            with self.subTest(arg=arg), patch.object(nord_bridge.getpass, "getpass") as prompt, \
                    patch.object(nord_bridge, "atomic_write") as write:
                replacement = "verify-x509-name " + arg if arg else ""
                source = self.subject_profile().replace(identity, replacement)
                with patch.object(nord_bridge, "read_source", return_value=source):
                    for action in (nord_bridge.check, nord_bridge.setup):
                        with self.assertRaises(ValueError) as caught:
                            action(Path("synthetic.ovpn"))
                        self.assertNotIn("nordvpn.com", str(caught.exception))
                prompt.assert_not_called()
                write.assert_not_called()

    def test_only_loopback_remotes_and_pinned_certificate(self):
        output, remote = self.convert("\ufeff" + self.original.replace("\n", "\r\n"))
        self.assertEqual(remote, ("8.8.8.8", 443))
        self.assertNotIn(remote[0], output)
        self.assertEqual(re.findall(r"(?m)^remote .*", output), ["remote 127.0.0.1 1"])
        self.assertEqual(re.findall(r"(?m)^http-proxy .*", output), ["http-proxy 127.0.0.1 31420"])
        self.assertIn("verify-x509-name us9999.nordvpn.com name\n", output)
        self.assertNotIn("remote-random", output)
        self.assertIn("remote-cert-tls server\n", output)
        self.assertNotIn("Z"*32, output)

    def test_android_import_full_ipv4_without_default_or_exclusions(self):
        for raw in (self.original, self.subject_profile()):
            output, _ = self.convert(raw)
            args = [shlex.split(line) for line in output.splitlines() if line.strip()]
            # ConfigParser.clearDefaults() starts with LAN exclusions enabled.
            # checkRedirectParameters reads both flags from redirect-gateway.
            self.assertEqual([a for a in args if a[0].startswith("redirect-")],
                             [["redirect-gateway", "!ipv4", "block-local"]])
            routes = [a for a in args if a[0].startswith("route")]
            self.assertEqual(routes, [["route", "0.0.0.0", "128.0.0.0", "vpn_gateway"],
                                      ["route", "128.0.0.0", "128.0.0.0", "vpn_gateway"]])
            halves = [ipaddress.IPv4Network((a[1], a[2])) for a in routes]
            self.assertEqual(list(ipaddress.collapse_addresses(halves)),
                             [ipaddress.IPv4Network("0.0.0.0/0")])
            self.assertFalse(any("net_gateway" in a or a[0] in
                                 ("ifconfig-ipv6", "allow-pull-fqdn", "tun-ipv6") for a in args))

    def test_push_filter_prefixes_do_not_consume_gateway_or_ipv4_dns(self):
        output, _ = self.convert(self.subject_profile())
        filters = [shlex.split(line)[1:] for line in output.splitlines() if line.startswith("pull-filter ")]

        def decision(push):
            return next((action for action, prefix in filters if push.startswith(prefix)), "accept")

        for option in ("redirect-gateway def1", "redirect-private bypass-dns",
                       "route 0.0.0.0 0.0.0.0", "route 10.0.0.0 255.0.0.0 net_gateway",
                       "route-ipv6 ::/0", "ifconfig-ipv6 2001:db8::2/64 2001:db8::1",
                       "dhcp-option DNS6 2001:db8::1"):
            self.assertEqual(decision(option), "ignore", option)
        for option in ("route-gateway 10.8.0.1", "ifconfig 10.8.0.2 255.255.255.0",
                       "dhcp-option DNS 10.8.0.1", "topology subnet", "ping 15", "cipher AES-256-GCM"):
            self.assertEqual(decision(option), "accept", option)

    def test_manual_tcp_80_check_setup_and_restart(self):
        with tempfile.TemporaryDirectory() as home, patch.object(Path, "home", return_value=Path(home)):
            downloads = Path(home) / "storage" / "downloads"
            downloads.mkdir(parents=True)
            raw = downloads / "nord.ovpn"
            raw.write_text(self.original.replace("remote 8.8.8.8 443", "remote 8.8.8.8 80"))
            config = Path(home) / "private.json"
            log = io.StringIO()
            with patch.object(nord_bridge, "CONFIG", config), contextlib.redirect_stdout(log), \
                    patch.object(sys.stdin, "isatty", return_value=True), \
                    patch.object(nord_bridge.getpass, "getpass", return_value="4"*64) as prompt:
                nord_bridge.check(raw)
                prompt.assert_not_called()
                self.assertFalse(config.exists())
                self.assertEqual(list(downloads.iterdir()), [raw])
                nord_bridge.setup(raw)
                self.assertEqual(json.loads(config.read_text())["remote_port"], 80)
                self.assertEqual(nord_bridge.load().remote_port, 80)
                self.assertEqual(nord_bridge.load().remote, "8.8.8.8")
            generated = (downloads / "WGNI-local.ovpn").read_text()
            self.assertIn("PROFILE_OK · TCP 80", log.getvalue())
            self.assertIn("IPv4 /1 + /1", log.getvalue())
            self.assertIn("route 0.0.0.0 128.0.0.0 vpn_gateway\n", generated)
            self.assertIn("route 128.0.0.0 128.0.0.0 vpn_gateway\n", generated)
            self.assertNotIn("8.8.8.8", log.getvalue() + generated)
            self.assertNotIn("4"*64, log.getvalue() + generated)
            self.assertEqual(re.findall(r"(?m)^remote .*", generated), ["remote 127.0.0.1 1"])
            self.assertIn("http-proxy 127.0.0.1 31420\n", generated)
            self.assertIn("verify-x509-name us9999.nordvpn.com name\n", generated)

    def test_port_comments_and_quotes_preserve_endpoint(self):
        for line in ("remote 8.8.8.8 80 # note", 'remote "8.8.8.8" "80" tcp-client',
                     "remote 8.8.8.8\nrport 80", "remote 8.8.8.8\nport 80 ; tcp",
                     "remote 8.8.8.8 80 tcp4-client"):
            with self.subTest(line=line):
                text, endpoint = self.convert(self.original.replace("remote 8.8.8.8 443", line))
                self.assertEqual(endpoint, ("8.8.8.8", 80))
                self.assertNotIn("8.8.8.8", text)

    def test_wrong_port_or_transport_does_not_fall_back(self):
        for args in ("80 udp", "443 udp", "80\nrport 443", "80\nport 22", "8080", "1", "0",
                     "80;443", "-1", "65536", "80 tcp x", "80\nremote 8.8.4.4 443", "", '"80'):
            with self.subTest(args=args), self.assertRaises(ValueError):
                self.convert(self.original.replace("8.8.8.8 443", "8.8.8.8 " + args))

    def test_refuse_ambiguous_or_dangerous_directives(self):
        for extra in ["remote 8.8.4.4 443", "http-proxy 127.0.0.1 1234", "connection",
                      "route-nopull", "pull-filter ignore redirect-gateway", "socks-proxy localhost",
                      "route 8.8.8.8", "route 0.0.0.0 0.0.0.0 net_gateway", "route-ipv6 ::/0",
                      "redirect-gateway def1", "redirect-private", "pull-filter accept route",
                      "dhcp-option DNS 127.0.0.1", "up untrusted", "askpass credentials", "<connection>",
                      "route-noexec", "plugin external", "auth-user-pass secret", "config external",
                      "management 127.0.0.1 1234", "script-security 2", "remote-random-hostname"]:
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                self.convert(self.original + extra + "\n")

    def test_missing_or_wrong_identity_and_private_endpoints(self):
        for old, new in [("8.8.8.8", "127.0.0.1"), ("8.8.8.8", "10.1.1.1"), ("8.8.8.8", "224.0.0.1"),
                         ("443", "22"), ("proto tcp", "proto udp"), ("remote-cert-tls server", ""),
                         ("auth-user-pass", "auth-user-pass login.txt"),
                         ("us9999.nordvpn.com name", "us9999.nordvpn.com.example.org name"),
                         ("nordvpn.com name", "nordvpn.com name-prefix"), ("<ca>", ""), ("</tls-auth>", "")]:
            with self.subTest(new=new), self.assertRaises(ValueError):
                self.convert(self.original.replace(old, new))

    def test_tls_crypt_alternative_preserves_key_and_rejects_duplicate_tls_blocks(self):
        crypt = self.original.replace("tls-auth", "tls-crypt").replace("key-direction 1", "")
        self.assertIn("<tls-crypt>", self.convert(crypt)[0])
        with self.assertRaises(ValueError):
            self.convert(self.original + crypt[crypt.index("<tls-crypt>"):])


if __name__ == "__main__":
    unittest.main()
