#!/bin/bash
# javac 的替代入口：走 java 的 jdk.compiler 模块直接编译。
#
# 为什么需要这个：
#   有些环境只装了 JRE（或 JDK 的 headless 包没装全），
#   /usr/bin/javac 不存在，但 jdk.compiler 模块其实在 JRE 里就有。
#   这时用 `java -m jdk.compiler/com.sun.tools.javac.Main` 一样能编译，
#   参数和 javac 完全一致。
#
# 用法与 javac 相同：./javac.sh -source 8 -target 8 -d out Foo.java
exec java -m jdk.compiler/com.sun.tools.javac.Main "$@"
