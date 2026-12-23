import copy, json, pathlib, unittest
from jsonschema import Draft202012Validator

ROOT = pathlib.Path(__file__).parents[1] / 'contracts/ouf.codelist-doubts.v1'
SCHEMA = json.loads((ROOT / 'ouf.codelist-doubts.v1.schema.json').read_text(encoding='utf-8'))
PAGE = json.loads((ROOT / 'page.json').read_text(encoding='utf-8'))
C, LIST = PAGE['contract'], PAGE['listId']


def valid(name, value):
    return Draft202012Validator({**SCHEMA, '$ref': '#/$defs/' + name}).is_valid(value)


class CodelistDoubtsContract(unittest.TestCase):
    def test_page(self):
        self.assertTrue(valid('page', PAGE))
        for change in ({'extra': 1}, {'page': 0}, {'items': PAGE['items'] * 26}):
            self.assertFalse(valid('page', {**PAGE, **change}))
        for item in ({**PAGE['items'][1], 'value': 'x'}, {**PAGE['items'][0], 'state': 'WITHDRAWN'}):
            self.assertFalse(valid('page', {**PAGE, 'items': [item]}))
        broken = copy.deepcopy(PAGE)
        broken['items'][0]['options'] = []
        self.assertFalse(valid('page', broken))

    def test_read_names_list_and_page_together(self):
        self.assertTrue(valid('read', {'contract': C}))
        self.assertTrue(valid('read', {'contract': C, 'listId': LIST, 'page': 2}))
        self.assertFalse(valid('read', {'contract': C, 'page': 2}))

    def test_approval_covers_only_named_doubts(self):
        doubt = PAGE['items'][0]['doubtId']
        command = {'contract': C, 'listId': LIST, 'page': 1, 'commandKey': LIST, 'choices': [{'doubtId': doubt, 'iri': None}]}
        self.assertTrue(valid('approve', command))
        self.assertTrue(valid('approve', {**command, 'choices': []}))
        self.assertFalse(valid('approve', {**command, 'all': True}))
        self.assertFalse(valid('approve', {**command, 'choices': [{'doubtId': doubt}]}))
        self.assertTrue(valid('approved', {'contract': C, 'listId': LIST, 'page': 1, 'saved': 1, 'closedBefore': 0}))


if __name__ == '__main__':
    unittest.main()
