package moe.n4tsu.ash;

interface IPrivilegedService {
    void destroy() = 16777114;
    void exit() = 1;
    String execWifi(in String[] args) = 2;
}
