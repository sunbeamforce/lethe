# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
import re,sys
src,dst,per=sys.argv[1],sys.argv[2],int(sys.argv[3])
t=open(src).read()
a=t.index("  switch (yyn)\n    {\n")
body_start=a+len("  switch (yyn)\n    {\n")
b=t.index("      default: break;\n    }\n",body_start)
body=t[body_start:b]
parts=re.split(r'(?m)^\s*case (\d+):[^\n]*\n',body)          # bison 3.x writes a comment after the colon, older bison does not
pre=parts[0]; assert pre.strip()=="",pre[:100]
cases=[(int(parts[i]),parts[i+1]) for i in range(1,len(parts),2)]
groups=[cases[i:i+per] for i in range(0,len(cases),per)]
funcs=[];disp=[]
for k,g in enumerate(groups):
    s="static __attribute__((noinline)) void yyact_%d(int yyn, YYSTYPE *yyvsp, YYLTYPE *yylsp, YYSTYPE *yyvalp, YYLTYPE *yylocp, core_yyscan_t yyscanner, int yynerrs)\n{\n  YYSTYPE yyval = *yyvalp; YYLTYPE yyloc = *yylocp; (void) yylsp; (void) yynerrs; (void) yyscanner;\n  switch (yyn)\n    {\n"%k
    for n,txt in g: s+="  case %d:\n%s"%(n,txt)
    s+="      default: break;\n    }\n  *yyvalp = yyval; *yylocp = yyloc;\n}\n\n"
    funcs.append(s)
    disp.append("  %sif (yyn <= %d) yyact_%d(yyn, yyvsp, yylsp, &yyval, &yyloc, yyscanner, yynerrs);\n"%("" if k==0 else "else ",g[-1][0],k))
dispatch="".join(disp)+"  else { }\n"
new=t[:a]+dispatch+t[b+len("      default: break;\n    }\n"):]
# insert functions before yyparse definition (find 'int\nyyparse' preamble: put before the line containing 'yyparse (core_yyscan_t yyscanner)' preceding 'int')
i=new.index("yyparse (core_yyscan_t yyscanner)")
i=new.rindex("\n/*----",0,i) if "\n/*----" in new[:i] else new.rindex("\nint\n",0,i)
new=new[:i]+"\n"+"".join(funcs)+new[i:]
open(dst,"w").write(new); print(len(cases),"cases in",len(groups),"functions")
