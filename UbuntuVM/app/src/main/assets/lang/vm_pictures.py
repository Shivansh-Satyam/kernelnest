"""Lets Matplotlib's show() save the pictures where the Virtual Machine app displays them. Used as MPLBACKEND by vm-run."""
import os
import time

from matplotlib._pylab_helpers import Gcf
from matplotlib.backend_bases import FigureManagerBase
from matplotlib.backends.backend_agg import FigureCanvasAgg

FigureCanvas = FigureCanvasAgg
FigureManager = FigureManagerBase
_count = 0


def show(*args, block=None, **kwargs):
    global _count
    folder = os.environ.get("VM_PICTURES", ".")
    os.makedirs(folder, exist_ok=True)
    for manager in Gcf.get_all_fig_managers():
        _count += 1
        path = os.path.join(folder, time.strftime("picture-%H%M%S-") + "%02d.png" % _count)
        manager.canvas.figure.savefig(path + ".part", format="png", dpi=150)
        os.replace(path + ".part", path)
    if block is not False:
        Gcf.destroy_all()
