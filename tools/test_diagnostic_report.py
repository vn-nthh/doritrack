import unittest
from diagnostic_report import frame_report, join_report, parse_android


class CorrelationTest(unittest.TestCase):
    def test_first_selection_and_winning_send_use_their_own_attempts(self):
        phone = [(20, 100, 7, 1, 40, 60, 1, 1, 64, 0, 0, 0),
                 (21, 200, 7, 1, 160, 100, 1, 0, 200, 0, 130, 1),
                 (21, 300, 7, 1, 250, 100, 2, 0, 300, 0, 215, 1)]
        host = [(1, 15, 7, 1, 40, 60, 250, 0, 0, 1, 2, 1)]
        times = frame_report((7, 1), phone, host)["timing_ns"]
        self.assertEqual(times["phone_callback_to_queue"], 40)
        self.assertEqual(times["phone_queue_to_first_selection"], 30)
        self.assertEqual(times["phone_first_selection_to_attempt"], 30)
        self.assertEqual(times["phone_winning_seal_and_send"], 50)

    def test_late_context_does_not_relabel_a_repair_as_the_first_attempt(self):
        phone = [(21, 300, 7, 1, 250, 100, 3, 0, 300, 0, 215, 1),
                 (23, 400, 7, 1, 100, 40, 60, 1, 130, 3, 1, 1)]
        times = frame_report((7, 1), phone, [])["timing_ns"]
        self.assertIsNone(times["phone_first_attempt"])
        self.assertIsNone(times["phone_first_attempt_to_ack"])
        self.assertEqual(times["phone_queue_to_first_selection"], 30)

    def test_duplicate_burst_compares_intervals_without_cross_clock_subtraction(self):
        def findings(sent, read):
            host = [(1, 90, 7, 1, 1, 2, 900_000_000, 0, 0, 1, 2, 1),
                    (13, 90 + read, 7, 1, 1, 2, 900_000_000 + sent, 0, 0, 1, 2, 1)]
            return frame_report((7, 1), [], host)["findings"]
        self.assertTrue(findings(10_000_000, 999_999))
        self.assertFalse(findings(9_999_999, 999_999))
        self.assertFalse(findings(10_000_000, 1_000_000))

    def test_repair_winner_uses_actual_winning_attempt_not_ordinal_guess(self):
        phone = [(21, 1000, 7, 9, 990, 10, 1, 0, 1000, 0, 0, 0),
                 (21, 3000, 7, 9, 2990, 10, 3, 0, 3000, 0, 0, 0),
                 (23, 4000, 7, 9, 10, 1, 2, 1, 990, 3, 1, 9)]
        host = [(1, 40, 7, 9, 1, 2, 2990, 0, 0, 1, 0, 1),
                (2, 50, 7, 9, 41, 0, 0, 0, 0, 0, 0, 0)]
        result = frame_report((7, 9), phone, host)
        self.assertEqual(result["winning_copy"], "repair")
        self.assertEqual(result["timing_ns"]["host_sink_attempts"], 9)
        self.assertEqual(result["timing_ns"]["phone_first_attempt_to_ack"], 3010)

    def test_sender_discard_is_not_assumed_lost_if_host_committed(self):
        frame = frame_report((7, 1), [(24, 100, 7, 1, 1, 1, 1, 1, 0, 0, 0, 0)],
                             [(2, 10, 7, 1, 9, 0, 0, 0, 0, 0, 0, 0)])
        self.assertEqual(frame["outcome"], "OS accepted")
        self.assertTrue(any("sender abandoned" in f for f in frame["findings"]))

    def test_missing_evidence_never_proves_packet_loss(self):
        frame = frame_report((7, 1), [(24, 100, 7, 1, 1, 1, 1, 1, 0, 0, 0, 0)], [])
        self.assertEqual(frame["outcome"], "sender discarded; host outcome unknown")

    def test_coarse_attempt_clock_does_not_fabricate_a_copy_winner(self):
        phone = [(21, 1000, 7, 1, 900, 100, ordinal, 0, 1000, 0, 0, 0) for ordinal in (1, 2)]
        host = [(1, 100, 7, 1, 1, 2, 900, 0, 0, 1, 0, 1)]
        self.assertEqual(frame_report((7, 1), phone, host)["winning_copy"], "ambiguous timestamp")

    def test_signed_android_ids_match_unsigned_host(self):
        header = "kind,at_ns,session,sequence,a,b,c,d,e,f,g,h\n"
        events, _, _ = parse_android({"a.csv": header + "20,100,-1,2,1,2,1,1,64,0,0,0\n" * 2})
        self.assertEqual(len(events), 1)
        result = join_report([], {"a.csv": header + "20,100,-1,2,1,2,1,1,64,0,0,0\n"})
        self.assertEqual(result["retained_frames"][0]["session"], "ffffffffffffffff")

    def test_single_copy_heartbeat_ordinal_two_is_classified_as_repair(self):
        # Bit 7 (0x80) marks single-copy frames (periodic heartbeats).
        hb_phone = [(21, 1000, 7, 10, 990, 10, 1, 0, 1000, 0, 980, 4 | 0x80),
                    (21, 6000, 7, 10, 5990, 10, 2, 0, 6000, 0, 5980, 4 | 0x80)]
        hb_host = [(1, 40, 7, 10, 1, 2, 5990, 0, 0, 4, 0, 1)]
        hb_res = frame_report((7, 10), hb_phone, hb_host)
        self.assertEqual(hb_res["winning_copy"], "repair")
        self.assertIn("first host delivery matched a repair attempt", hb_res["findings"])

        # Two-copy frames (without 0x80) still classify ordinal 2 as redundant.
        two_phone = [(21, 1000, 7, 11, 990, 10, 1, 0, 1000, 0, 980, 1),
                     (21, 1100, 7, 11, 1090, 10, 2, 0, 1100, 0, 1080, 1)]
        two_host = [(1, 40, 7, 11, 1, 2, 1090, 0, 0, 1, 0, 1)]
        two_res = frame_report((7, 11), two_phone, two_host)
        self.assertEqual(two_res["winning_copy"], "redundant")
        self.assertNotIn("first host delivery matched a repair attempt", two_res["findings"])


if __name__ == "__main__":
    unittest.main()
