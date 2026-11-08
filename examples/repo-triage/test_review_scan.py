import sqlite3
import unittest
from types import SimpleNamespace
from reviews import scan_numbers, advance_scan

class ReviewScanTest(unittest.TestCase):
    def test_cursor_wraps_and_skips_unfinished(self):
        db=sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.executescript("CREATE TABLE items(repo TEXT,number INT,kind TEXT); CREATE TABLE events(id INT,repo TEXT,number INT,state TEXT,payload TEXT DEFAULT '{}'); CREATE TABLE github_review_deliveries(event_id INT,commit_sha TEXT,state TEXT,review_id INT,url TEXT);")
        for n in range(1,9):
            db.execute("INSERT INTO items VALUES('a/b',?,'PR')",(n,))
            db.execute("INSERT INTO events(id,repo,number,state) VALUES(?,'a/b',?,?)",(n,n,'RUNNING' if n==3 else 'DONE'))
        store=SimpleNamespace(db=db)
        self.assertEqual([1,2,4],scan_numbers(store,'a/b',3))
        advance_scan(store,'a/b',4)
        self.assertEqual([5,6,7],scan_numbers(store,'a/b',3))
        advance_scan(store,'a/b',7)
        self.assertEqual([8,1,2],scan_numbers(store,'a/b',3))
        self.assertEqual([],scan_numbers(store,'other/repo',3))

    def test_published_event_skips_but_unknown_receipt_and_new_head_return(self):
        db=sqlite3.connect(':memory:');self.addCleanup(db.close)
        db.executescript("CREATE TABLE items(repo TEXT,number INT,kind TEXT); CREATE TABLE events(id INT,repo TEXT,number INT,state TEXT,payload TEXT); CREATE TABLE github_review_deliveries(event_id INT,commit_sha TEXT,state TEXT,review_id INT,url TEXT); INSERT INTO items VALUES('a/b',1,'PR'); INSERT INTO events VALUES(1,'a/b',1,'DONE','{\"head_sha\":\"a\"}'); INSERT INTO github_review_deliveries VALUES(1,'a','PUBLISHED',7,'url');")
        store=SimpleNamespace(db=db)
        self.assertEqual([],scan_numbers(store,'a/b',5))
        db.execute("INSERT INTO github_review_deliveries VALUES(1,'a','SUBMITTING',NULL,NULL)")
        self.assertEqual([1],scan_numbers(store,'a/b',5))
        db.execute("DELETE FROM github_review_deliveries WHERE state='SUBMITTING'")
        db.execute("INSERT INTO events VALUES(2,'a/b',1,'DONE','{\"head_sha\":\"b\"}')")
        self.assertEqual([1],scan_numbers(store,'a/b',5))
