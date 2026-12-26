% Runs an Octave program: tells the line of a mistake, and saves its charts where the Virtual Machine app displays them. Used by vm-run.
function vm_run (file, charts)
  if (charts)
    % Gnuplot draws without a screen, the other ways need one.
    warning ("off", "Octave:gnuplot-graphics");
    if (any (strcmp (available_graphics_toolkits (), "gnuplot")))
      graphics_toolkit ("gnuplot");
    endif
    set (0, "defaultfigurevisible", "off");
  endif
  code = 0;
  try
    evalin ("base", ["source (\"" file "\");"]);
  catch e
    code = 1;
    place = "";
    found = regexp (e.message, 'near line (\d+)(?:, column (\d+))?.* file \D?([^\s'']+)', "tokens", "once");
    if (! isempty (found))
      place = sprintf ("%s:%s: ", file, found{1});
    else
      for i = 1:numel (e.stack)
        [~, name] = fileparts (file);
        if (strcmp (e.stack(i).file, file) || strcmp (e.stack(i).name, name))
          place = sprintf ("%s:%d:%d: ", file, e.stack(i).line, max (e.stack(i).column, 1));
          break;
        endif
      endfor
    endif
    fprintf (stderr, "%serror: %s\n", place, e.message);
  end_try_catch
  if (charts)
    warning ("off", "all");
    drawnow ();
    figures = sort (get (0, "children"));
    for i = 1:numel (figures)
      name = fullfile (getenv ("VM_PICTURES"), sprintf ("picture-%s-%02d.png", strftime ("%H%M%S", localtime (time ())), i));
      try
        print (figures(i), name, "-dpngcairo", "-r100");
      catch e
        fprintf (stderr, "The chart could not be drawn: %s\n", e.message);
      end_try_catch
    endfor
  endif
  exit (code);
endfunction
