-- 投稿・リプライを300字、自己紹介を200字に広げた(2026-12-04)。
-- 字数は見た目の1文字で数えるので、家族の絵文字(1字で11文字分)などが並んでも入るよう、列を4000文字にする
ALTER TABLE posts MODIFY body VARCHAR(4000) NOT NULL;
ALTER TABLE replies MODIFY body VARCHAR(4000) NOT NULL;
ALTER TABLE users MODIFY bio VARCHAR(4000);
-- 通報した時点の投稿の本文の写し
ALTER TABLE reports MODIFY post_body VARCHAR(4000) NULL;
