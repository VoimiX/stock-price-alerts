import unittest
from nginx_reasons import Matcher


class DiagnosticsTest(unittest.TestCase):
    def test_match(self):
        m = Matcher()
        error = b'<190>Dec 18 01:39:27 tp_err: 2026/12/18 01:39:27 [info] 172117#172117: *1 '
        end = b'<190>Dec 18 01:39:27 tp_end: 172117 1 ' + b'a'*32 + b' 400'
        m.accept(error + b'client sent plain HTTP request to HTTPS port, client: secret', 1)
        self.assertIsNone(m.accept(end.replace(b'172117', b'172118'), 1))
        self.assertEqual('a'*32 + ' plain_http', m.accept(end, 2))
        self.assertIsNone(m.accept(end, 2))
        m.accept(error + b'unknown request: client sent invalid method', 3)
        self.assertIsNone(m.accept(end, 4))
        m.accept(error + b'client sent invalid method', 5)
        self.assertIsNone(m.accept(end, 11))


if __name__ == '__main__':
    unittest.main()
