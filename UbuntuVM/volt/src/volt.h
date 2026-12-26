// What the parts of the control panel share. volt_ui.c: the screen, keys and touches. volt_pages.c: the pages. volt.c: commands.
#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <locale.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/sysinfo.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>
#include <wchar.h>

enum { K_NONE, K_ENTER = 13, K_ESC = 27, K_BACK = 127, K_UP = 1000, K_DOWN, K_LEFT, K_RIGHT, K_PGUP, K_PGDN, K_HOME, K_END, K_DEL, K_WUP, K_WDOWN, K_SIZE, K_ITEM = 2000 };

#define OFF "\033[0m"
#define BOLD "\033[1m"
#define PALE "\033[38;2;226;232;235m"
#define GREY "\033[38;2;139;152;160m"
#define LINE "\033[38;2;48;60;66m"
#define WARN "\033[38;2;255;180;84m"
#define BAD "\033[38;2;255;110;110m"
#define PICK "\033[48;2;16;46;38m"

extern int cols, rows;
extern char MAIN[32];            // the colour the user chose

// the screen
void ui_open(void);
void ui_close(void);
int key(int wait);               // the next key, touch or change of size; K_NONE after wait milliseconds (-1: for ever)
void begin(const char *title);   // a new picture with its title line
void row(int y, const char *f, ...) __attribute__((format(printf, 2, 3)));
void zone(int y, int from, int to, int k);   // touching this part of a line is the same as key k
void end(const char *keys);      // the line at the bottom ("e Edit|d Delete"), then everything goes to the screen
void toast(const char *f, ...) __attribute__((format(printf, 1, 2)));   // a message at the bottom, until the next key
char *cut(const char *s, int w); // s in exactly w columns
int width(const char *s);
char *bar(int w, double part);
char *size(double bytes);

struct item { char *a, *b, *c; long v; };    // name, second line, right side
struct list { struct item *i; int n, max, at, top, lines; };
void add(struct list *l, const char *a, const char *b, const char *c, long v);
void empty(struct list *l);
void draw(struct list *l, int y, int h);
int moved(struct list *l, int k);            // 1: the key only moved the mark
int picked(struct list *l, int k);           // a touch on an item marks it and counts as Enter

int choose(const char *title, const char *text, const char *options);   // options "One|Two|Three"; the index or -1
int ask(const char *title, const char *text, char *b, size_t n, int secret);   // 1: something was entered
void view(const char *title, char *text, int from_end);
int outside(const char *title, const char *cmd, int stay);   // a command on the plain screen, then back; stay: only after a key. Returns its result

// the rest
int get(const char *file, char *b, size_t n);
char *all(const char *file, size_t max);
int put(const char *file, const char *f, ...) __attribute__((format(printf, 2, 3)));
int tell(const char *f, ...) __attribute__((format(printf, 1, 2)));     // a line to the init program
char *quote(const char *s);      // safe inside a shell command
int page(const char *name);
void look(void);
int have(const char *program);
char *packages_all(void);        // NAME tab WHAT IT IS tab ITS COMMANDS, one line for each package of Alpine; NULL when the index is not there
void setting(const char *name, const char *value);
int service_line(const char *name, const char *state, const char *cmd); // cmd NULL: keep, "": remove
