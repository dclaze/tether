import {DatabaseSync} from 'node:sqlite';
import {readFileSync} from 'node:fs';
export function sqlite(path=':memory:'){
  const db=new DatabaseSync(path);
  db.exec(readFileSync(new URL('./schema.sql',import.meta.url),'utf8'));
  return {
    prepare(sql){
      const stmt=db.prepare(sql);
      const bind=(...args)=>({bind,first:()=>stmt.get(...args)??null,all:()=>({results:stmt.all(...args)}),run:()=>stmt.run(...args)});
      return bind();
    }, close:()=>db.close(), exec:sql=>db.exec(sql)
  };
}
