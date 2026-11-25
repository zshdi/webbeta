"""记录 Java 侧 Spider.download() 传入的依赖落地目录。

这个 Chaquopy runtime 的 Platform 没有 getApplication()（真机实证），参照版用的
Python.getPlatform().getApplication().getCacheDir() 在此不可用。Java 的 download()
会把依赖文件的绝对路径传给 app.download()，这里记录其目录，作为 loadModule()
加载依赖的单一路径来源：既和下载到同一目录，又完全不依赖任何 Java 类导入
（函数内 Java import 不被 Chaquopy 静态扫描保留，会 ModuleNotFoundError）。
"""

_dependency_dir = None


def set_dependency_dir(path):
    global _dependency_dir
    if path:
        import os
        directory = os.path.dirname(path)
        if directory:
            _dependency_dir = directory


def dependency_dir():
    return _dependency_dir