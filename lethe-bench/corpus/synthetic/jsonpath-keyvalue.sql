-- sqlstate: exact
select jsonb_path_query_array('{"a": 1, "b": [1, 2]}', '$.keyvalue()');
select jsonb_path_query_array('{"a": 1, "b": [1, 2]}', '$.keyvalue().key');
select jsonb_path_query_array('{"a": 1, "b": [1, 2]}', '$.keyvalue().value');
select jsonb_path_query_array('{"a": 1, "b": [1, 2]}', '$.keyvalue().id');
select jsonb_path_query_array('{}', '$.keyvalue()');
select jsonb_path_query_array('[{"a": 1}]', 'strict $.keyvalue()');
select jsonb_path_query_array('1', '$.keyvalue()');
select jsonb_path_query_array('1', 'strict $.keyvalue()');
select jsonb_path_query_array('[1, 2]', '$[*].keyvalue()');
select jsonb_path_query_array('{"a": 1}', '$.keyvalue() ? (@.key == "a")');
select jsonb_path_query_array('{"a": 1, "b": 2}', '$.keyvalue() ? (@.value > 1).key');
select jsonb_path_exists('{"a": 1}', '$.keyvalue()');
