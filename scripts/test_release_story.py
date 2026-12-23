"""Unit tests for scene selection, self-contained books and release safeguards."""
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from xml.etree import ElementTree
from zipfile import ZipFile

from PIL import Image, ImageDraw
import release_story
from story_samples import DEFAULT, SUBJECTS, sample_book, select_subjects


class StoryTest(unittest.TestCase):
    def test_routing_keeps_order_and_does_not_lose_later_updates(self):
        notes = '表格、人物卡、图文绕排；修复脚注、注音和列表。'
        self.assertEqual(['profile', 'float', 'footnote', 'ruby', 'toc'], [s.key for s in select_subjects(notes)])
        self.assertEqual([DEFAULT], select_subjects('其他优化'))
        self.assertEqual(['backup', 'reader'], [s.key for s in select_subjects('WebDAV 同步')])

    def test_books_are_parseable_and_self_contained(self):
        with tempfile.TemporaryDirectory() as tmp:
            for subject in (*SUBJECTS, DEFAULT):
                if subject.scene != 'reader':
                    continue
                book = sample_book(Path(tmp)/'demo.epub', subject.key, 'test')
                with ZipFile(book) as archive:
                    self.assertIsNone(archive.testzip())
                    for name in archive.namelist():
                        if name.endswith(('.xhtml', '.opf', '.xml')):
                            root = ElementTree.fromstring(archive.read(name))
                            for item in root.iter():
                                for attr in ('href', 'src'):
                                    ref = item.get(attr, '').partition('#')[0]
                                    if ref:
                                        self.assertIn(ref, archive.namelist())

    def test_stale_or_reused_book_is_not_ready(self):
        old = 'open mode=cover bytes=42\nImported & inserted: reader-lab (EPUB)\ncur READY pages=1\n'
        self.assertTrue(release_story.reader_ready(old, 42, 'cover'))
        self.assertFalse(release_story.reader_ready(old, 43, 'cover'))
        self.assertFalse(release_story.reader_ready(old+'open mode=cover bytes=42\nReuse existing book: a', 42, 'cover'))

    def test_note_target_matches_the_single_colored_marker(self):
        frame = Image.new('RGB', (720, 1280), '#fffcf5')
        with self.assertRaises(RuntimeError):
            release_story.note_center(frame)
        ImageDraw.Draw(frame).rectangle((285, 178, 307, 198), fill='#165ec2')
        self.assertEqual((296, 188), release_story.note_center(frame))
        ImageDraw.Draw(frame).rectangle((15, 18, 33, 36), fill='#165ec2')
        with self.assertRaises(RuntimeError):
            release_story.note_center(frame)

    def test_events_are_bound_to_one_reader_process(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp)/'events.log'
            log.write_text('I/ReaderLab( 5123): open mode=cover bytes=420\n'
                           'I/ExtOpen ( 5123): Imported & inserted: reader-lab (EPUB)\n'
                           'I/PageLevelCore(15123): cur READY pages=1\n', encoding='utf-8')
            lines = release_story.pid_events(log, '5123')
            self.assertNotIn('READY', lines)
            self.assertFalse(release_story.reader_ready(lines+'\ncur READY pages=1', 42, 'cover'))
            self.assertTrue(release_story.reader_ready(lines+'\ncur READY pages=1', 420, 'cover'))

    @patch.object(release_story, 'launch_events')
    def test_does_not_publish_partial_or_duplicate_screens(self, _events):
        def identical(device, subject, path, *args):
            frame = Image.new('L', (180, 320), 244)
            ImageDraw.Draw(frame).rectangle((20, 30, 40, 60), fill=0)
            frame.save(path)
            return frame
        with tempfile.TemporaryDirectory() as tmp:
            notes = Path(tmp)/'notes.txt'
            notes.write_text('表格与注音', encoding='utf-8')
            out = Path(tmp)/'shots'
            cli = ['story', '--notes', str(notes), '--out', str(out), '--serial', 'test', '--raw-only']
            with patch.object(sys, 'argv', cli), patch.object(release_story, 'capture_subject', identical):
                with self.assertRaisesRegex(RuntimeError, '重复'):
                    release_story.main()
            self.assertEqual([], list(out.iterdir()))


if __name__ == '__main__':
    unittest.main()
