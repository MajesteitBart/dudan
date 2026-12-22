import unittest

from match import Box, Control, Word, find, fuse


def words(*rows):
    return [Word(text, box, line) for text, box, line in rows]


class FindTest(unittest.TestCase):
    def test_text_inside_a_box_names_it(self):
        read = words(("New", (10, 10, 40, 24), 0), ("issue", (44, 10, 80, 24), 0))
        pick = find(fuse([Box((0, 0, 90, 34))], read, []), "New issue", read)
        self.assertEqual(((0, 0, 90, 34), "exact"), (pick.item.box, pick.reason))

    def test_label_names_an_icon(self):
        items = fuse([Box((100, 0, 130, 30))], [], [Control("Zoeken", "Button", (98, 0, 132, 32))])
        pick = find(items, "zoeken")
        self.assertEqual({"box", "label"}, pick.item.sources)

    def test_two_places_with_the_same_name_are_refused(self):
        items = fuse([], [], [Control("Delete", "Button", (0, 0, 50, 20)), Control("Delete", "Button", (0, 40, 50, 60))])
        self.assertEqual("ambiguous", find(items, "Delete").reason)

    def test_nested_boxes_with_one_name_are_one_place(self):
        read = words(("Views", (24, 10, 60, 24), 0))
        items = fuse([Box((0, 0, 240, 34)), Box((22, 8, 62, 26))], read, [])
        self.assertEqual("exact", find(items, "Views", read).reason)

    def test_small_reading_mistakes_are_accepted(self):
        read = words(("Busi", (0, 0, 20, 12), 0), ("nesses", (24, 0, 60, 12), 0), ("lnstellingen", (0, 40, 90, 52), 1))
        items = fuse([], read, [])
        self.assertEqual("exact", find(items, "Businesses", read).reason)
        self.assertEqual("near", find(items, "Instellingen", read).reason)

    def test_lookalikes_are_not_the_target(self):
        read = words(("Goedgekeurd", (0, 0, 90, 12), 0), ("Afkeuren", (0, 40, 70, 52), 1), ("1043", (0, 80, 30, 92), 2))
        items = fuse([], read, [])
        for wanted in ("Goedkeuren", "1042"):
            self.assertIsNone(find(items, wanted, read).item, wanted)

    def test_a_different_ending_is_a_different_word(self):
        for shown, wanted in (("Goedkeuring", "Goedkeuren"), ("Projects", "Project"), ("Unsubscribe", "Subscribe"), ("Reply", "Replay")):
            self.assertIsNone(find(fuse([], words((shown, (0, 0, 90, 12), 0)), []), wanted).item, shown)
        self.assertEqual("near", find(fuse([], words(("instellingen wijziqen", (0, 0, 90, 12), 0)), []), "instellingen wijzigen").reason)

    def test_save_as_is_not_save(self):
        items = fuse([], [], [Control("Save as", "Button", (0, 0, 60, 20))])
        self.assertEqual("missing", find(items, "Save").reason)

    def test_exact_name_wins_over_a_near_one(self):
        items = fuse([], [], [Control("Project", "Button", (0, 0, 60, 20)), Control("Projects", "Button", (0, 40, 60, 60))])
        self.assertEqual((0, 40, 60, 60), find(items, "Projects").item.box)

    def test_columns_on_one_line_stay_separate(self):
        read = words(("Open", (0, 0, 30, 12), 0), ("Closed", (300, 0, 340, 12), 0))
        self.assertEqual((300, 0, 340, 12), find(fuse([], read, []), "Closed", read).item.box)

    def test_link_inside_a_sentence_is_found_once(self):
        read = words(("Lees", (0, 0, 28, 12), 0), ("de", (32, 0, 44, 12), 0), ("privacyverklaring", (48, 0, 150, 12), 0), ("eerst", (154, 0, 190, 12), 0), ("door", (194, 0, 220, 12), 0))
        pick = find(fuse([], read, []), "privacyverklaring", read)
        self.assertEqual(("phrase", (48, 0, 150, 12)), (pick.reason, pick.item.box))

    def test_unread_button_is_not_replaced_by_a_longer_one(self):
        # "Opslaan" itself was not read, only the button next to it.
        read = words(("Opslaan", (380, 0, 430, 12), 0), ("en", (434, 0, 446, 12), 0), ("sluiten", (450, 0, 496, 12), 0))
        for boxes in ([Box((290, -8, 365, 20)), Box((370, -8, 510, 20))], []):
            self.assertIsNone(find(fuse(boxes, read, []), "Opslaan", read).item)

    def test_control_wins_over_the_caption_beside_it(self):
        read = words(("Taal", (0, 0, 28, 12), 0))
        items = fuse([Box((-2, -2, 30, 14), kind="Text")], read, [Control("Taal", "ComboBox", (200, -5, 300, 20))])
        self.assertEqual((200, -5, 300, 20), find(items, "Taal", read).item.box)

    def test_two_equal_names_are_refused_when_only_one_has_a_box(self):
        labels = [Control("Bekijken", "Button", (0, 0, 80, 30)), Control("Bekijken", "Button", (0, 60, 80, 90))]
        self.assertEqual("ambiguous", find(fuse([Box((0, 0, 80, 30))], [], labels), "Bekijken").reason)

    def test_wrapped_link_is_clicked_on_its_text(self):
        read = words(("Time", (300, 0, 340, 12), 0), ("complexity", (0, 20, 70, 32), 1))
        point = find(fuse([Box((0, 0, 340, 32))], read, []), "Time complexity", read).item.point
        self.assertTrue(any(w.box[0] <= point[0] <= w.box[2] and w.box[1] <= point[1] <= w.box[3] for w in read))

    def test_label_corrects_a_box_drawn_too_wide(self):
        items = fuse([Box((0, 0, 80, 30))], [], [Control("Undo", "Button", (0, 0, 42, 30)), Control("Redo", "Button", (44, 0, 80, 30))])
        for name, middle in (("Undo", 21), ("Redo", 62)):
            self.assertEqual(middle, find(items, name).item.point[0])

    def test_one_letter_must_match_as_written(self):
        self.assertIsNone(find(fuse([], words(("Ë-", (0, 0, 10, 10), 0)), []), "E").item)

    def test_link_inside_a_field_is_not_clicked_for_the_field(self):
        read = words(("Waar", (180, 5, 210, 17), 0), ("is", (214, 5, 222, 17), 0), ("dit?", (226, 5, 250, 17), 0))
        items = fuse([Box((0, 0, 300, 24))], read, [Control("Zoeken", "Edit", (0, 0, 300, 24))])
        self.assertEqual((150, 12), find(items, "Zoeken", read).item.point)

    def test_label_that_wraps_is_clicked_on_its_own_words(self):
        read = words(("Dank", (0, 0, 30, 12), 0), ("aan", (34, 0, 60, 12), 0), ("OSMF-", (250, 0, 300, 12), 0), ("bedrijfsleden", (0, 20, 80, 32), 1), ("en", (84, 20, 96, 32), 1))
        items = fuse([Box((0, 0, 300, 32))], read, [Control("OSMF-bedrijfsleden", "Hyperlink", (0, 0, 300, 32))])
        self.assertIn(find(items, "OSMF-bedrijfsleden", read).item.point, [(275, 6), (40, 26)])

    def test_disagreeing_sources_are_flagged(self):
        read = words(("Send", (10, 5, 40, 17), 0))
        item = fuse([Box((0, 0, 60, 24))], read, [Control("Delete draft", "Button", (0, 0, 60, 24))])[0]
        self.assertTrue(item.disagrees)
        self.assertEqual("disagree", find([item], "Delete draft").reason)

    def test_label_that_lags_behind_the_screen_is_not_trusted(self):
        read = words(("Goedkeuring", (40, 14, 110, 26), 0))
        items = fuse([], read, [Control("Goedkeuren", "Button", (0, 0, 150, 40))])
        self.assertEqual("disagree", find(items, "Goedkeuren", read).reason)

    def test_label_that_says_more_than_the_screen_is_fine(self):
        read = words(("Labels", (10, 5, 50, 17), 0))
        items = fuse([], read, [Control("Labels 96", "Hyperlink", (0, 0, 60, 24))])
        self.assertEqual("exact", find(items, "Labels", read).reason)


if __name__ == "__main__":
    unittest.main()
